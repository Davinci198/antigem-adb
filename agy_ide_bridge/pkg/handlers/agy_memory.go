package handlers

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"errors"
	"io"
)

// A projection of LanguageServerService.proto. A nil leaf keeps a length-delimited
// string. Keep one Step (possibly empty) per index so the app's prompt IDs stay stable.
// Media, tool output, thoughts and unknown fields are skipped directly on the socket.
type textFields map[uint64]textFields

var memoryFields = textFields{
	1: { // GetCascadeTrajectoryStepsResponse.steps
		19: { // user_input
			1: nil, 2: nil, 16: nil, // query, user_response, tags
			3: {1: nil, 2: {27: {1: {1: nil}}}}, // items: text, item.slash_command.info.name
		},
		20: {1: nil}, // planner_response.response
	},
}

type wireInput struct {
	r    *bufio.Reader
	pos  int64
	emit func([]byte) error
}

func (w *wireInput) ReadByte() (byte, error) {
	b, err := w.r.ReadByte()
	if err == nil {
		w.pos++
	}
	return b, err
}

func agyMemorySteps(r *bufio.Reader) ([]byte, error) {
	w := wireInput{r: r}
	var out bytes.Buffer
	if err := w.project(&out, memoryFields, -1); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}

// Only descend through the fixed schema above. A truncated field invalidates the
// entire response: the client must never save a prefix as a complete snapshot.
func (w *wireInput) project(out *bytes.Buffer, fields textFields, end int64) error {
	var nested bytes.Buffer
	for end < 0 || w.pos < end {
		key, err := binary.ReadUvarint(w)
		if err == io.EOF && end < 0 {
			return nil
		}
		if err != nil {
			return err
		}
		var size uint64
		switch key & 7 {
		case 0:
			_, err = binary.ReadUvarint(w)
		case 1:
			size = 8
		case 2:
			size, err = binary.ReadUvarint(w)
		case 5:
			size = 4
		default:
			return errors.New("invalid protobuf field")
		}
		if err != nil {
			return err
		}
		if size > 1<<31-1 || (end >= 0 && w.pos+int64(size) > end) {
			return errors.New("invalid protobuf length")
		}
		next, keep := fields[key>>3]
		if !keep || key&7 != 2 {
			if _, err = w.r.Discard(int(size)); err != nil {
				return err
			}
			w.pos += int64(size)
			continue
		}
		if next != nil {
			nested.Reset()
			if err = w.project(&nested, next, w.pos+int64(size)); err != nil {
				return err
			}
			size = uint64(nested.Len())
		}
		if end < 0 && w.emit != nil {
			if err := w.emit(nested.Bytes()); err != nil {
				return err
			}
			continue
		}
		if uint64(out.Len())+size+20 > maxAgyStepBytes {
			return errAgyStepTooBig
		}
		var header [20]byte
		n := binary.PutUvarint(header[:], key)
		n += binary.PutUvarint(header[n:], size)
		out.Write(header[:n])
		if next != nil {
			out.Write(nested.Bytes())
		} else {
			if _, err = io.CopyN(out, w.r, int64(size)); err != nil {
				return err
			}
			w.pos += int64(size)
		}
	}
	return nil
}

// The phone requests framed text-only steps. A zero-length record is a
// real (empty) step. -1 is the commit marker, absent on a truncated stream.
// Retain only the newest 60 for background sync even if the hub ignored
// its offset. The first integer counts discarded steps for stable prompt IDs.
func sendMemorySteps(dst io.Writer, src *bufio.Reader, tail bool) error {
	const limit = 60
	var recent [limit][]byte
	count, total := 0, 0
	send := func(b []byte) error {
		if len(b) > 8<<20 {
			return errAgyStepTooBig
		}
		if err := binary.Write(dst, binary.BigEndian, int32(len(b))); err != nil {
			return err
		}
		_, err := dst.Write(b)
		return err
	}
	wire := wireInput{r: src}
	if !tail {
		if err := binary.Write(dst, binary.BigEndian, int32(0)); err != nil {
			return err
		}
		wire.emit = send
	} else {
		wire.emit = func(b []byte) error {
			at := count % limit
			total += len(b) - len(recent[at])
			if total > 8<<20 {
				return errAgyStepTooBig
			}
			recent[at] = append([]byte(nil), b...)
			count++
			return nil
		}
	}
	if err := wire.project(&bytes.Buffer{}, memoryFields, -1); err != nil {
		return err
	}
	if tail {
		skip := max(0, count-limit)
		if err := binary.Write(dst, binary.BigEndian, int32(skip)); err != nil {
			return err
		}
		for i := skip; i < count; i++ {
			if err := send(recent[i%limit]); err != nil {
				return err
			}
		}
	}
	return binary.Write(dst, binary.BigEndian, int32(-1))
}
