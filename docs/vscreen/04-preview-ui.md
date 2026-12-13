# Settings, preview and notification

## Settings → Android Automation

A new card below the existing shell-access step (`AndroidAutomationScreen.kt`), shown only on Android 11+:

- **Virtual screen** switch: "Let the AI open apps on a hidden second screen, so you can keep using your phone."
- Needs line: "Needs ADB, Shizuku or root (step 3)." Greyed out until shell access is ready.
- **Size**: Light · Balanced · Sharp, with the resulting pixels (e.g. "810 × 1800").
- **Stop after idle**: 5 / 10 / 30 min / never.
- Version note on 11–13: "Works, but the keyboard or focus may sometimes jump to your screen. Best on Android 14+."
- **Open virtual screen** button → preview.

All strings go to `strings.xml` (new keys; translations follow the deferred i18n work).

## Preview screen (`ui/vscreen/VScreenScreen.kt`)

The standalone activity and the overlay in the main app window share the preview and its controls.

```
┌───────────────────────────────┐
│ ← Virtual screen   ● AI active│  top bar: back, status dot (AI used it in the last 5 s)
├───────────────────────────────┤
│                               │
│     live virtual screen       │  aspect-fit, ≤ 30 fps
│     (touch passes through)    │
│                               │
├───────────────────────────────┤
│ [Type…              ] [Send]  │  text box → ACTION_SET_TEXT on the focused field on N
├───────────────────────────────┤
│ ◁ Back  ▦ Apps  ⇪ To my screen  ■ Stop │
└───────────────────────────────┘
```

- **Touch passthrough**: preview coordinates → display coordinates (scale by the aspect-fit factor) → helper injection
  on N. Single touch, long press and drag first; multi-touch later.
- **Back**: BACK key on N.
- **Apps**: a sheet with the installed launchable apps (`launchableApps`) → `LAUNCH` on N.
- **To my screen**: moves the app in front on N to the main screen (`MOVE`); AntiGem goes to the background so the
  user sees it.
- **Bring here** (in the Apps sheet, "Running on your screen" section): moves a task from the main screen to N.
- **Stop**: same as `android_virtual_screen stop`, after a confirm dialog when an app is on it.
- **Typing**: the virtual screen has no keyboard (IME policy `HIDE`), so the text box sends text to the focused field.
  Enter → ENTER key on N.
- The preview draws frames while it is open and resumed. The display and frame reader stay active for automation
  screenshots when the preview is minimized.

## Entry points

1. Settings → Android Automation → Open virtual screen.
2. The ongoing notification's **Watch** button.
3. In the main app window, a circular **Virtual screen** button appears while the display is running. Drag it to move
   it or tap to open the live preview. Minimize or press Back to return to the button.
   Android tool cards can also open the standalone preview via **Watch**.

## Ongoing notification

While the state is Running: "AI is using a virtual screen · <app in front>", with **Watch** and **Stop** buttons. It
uses its own low-importance channel (no sound) and disappears when the screen stops.

## Later (not in the first version)

- Floating mini preview over other apps, with the overlay permission the pet already uses.
- Picture-in-picture of the preview.
- More than one virtual screen.
