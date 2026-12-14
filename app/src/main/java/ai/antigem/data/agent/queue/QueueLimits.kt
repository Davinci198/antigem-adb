package ai.antigem.data.agent.queue

/** Bounds apply across all chats. Bridge file references count only as metadata. */
internal object QueueLimits {
    const val MAX_TEXT = 100_000
    private const val MAX_MEDIA = 8L * 1024 * 1024

    fun valid(queues: Collection<ChatQueue>): Boolean {
        var count = 0
        var metadata = 0L
        var inMemory = 0L
        var totalMedia = 0L
        for (q in queues) {
            if (q.items.size > 50) return false
            metadata += q.key.chat.length + q.key.server.length
            for (item in q.items) {
                if (++count > 200 || item.text.length > MAX_TEXT || item.attachments.size > 32) return false
                metadata += item.text.length
                if (item.media.any { (index, size) -> index !in item.attachments.indices || size <= 0 }) return false
                var media = 0L
                item.attachments.forEachIndexed { index, a ->
                    metadata += 256L + a.name.length + a.path.length + a.localUri.orEmpty().length +
                        a.id.length + a.mimeType.orEmpty().length + a.url.orEmpty().length
                    val size = a.base64.orEmpty().length
                    inMemory += size
                    media += size.toLong() + (item.media[index] ?: 0)
                }
                totalMedia += media
                if (metadata > 800_000 || inMemory > MAX_MEDIA || media > MAX_MEDIA || totalMedia > MAX_MEDIA * 16) return false
            }
        }
        return true
    }
}
