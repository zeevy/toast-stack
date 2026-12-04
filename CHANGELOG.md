# Changelog

Changes to the ToastStack library, newest first. "Behavior changes" lists what an app can notice without changing its code. "API" lists changes to public signatures; the public API is kept in `toaststack/api/toaststack.api`, and CI fails when it changes without an update.

## 1.6.1 (2026-12-04)

### Behavior changes

- `handle.await()` and `handle.onDismiss {}` on a toast that has already gone (dismissed, timed out or evicted) answer at once with `DismissReason.Programmatic`. Before, `await()` waited forever and `onDismiss` was dropped. (#97)
- With duplicate detection on, the `onDismiss` of a repeated `show()` call runs when the card goes, after the first card's. Before, it was dropped. (#98)
- `onShow` runs once even when the screen rotates during the enter animation, and it uses the `onShow` set last through the handle. A toast dismissed during its enter animation no longer runs `onShow`. (#99)
- `dismissAll()` on the main thread also removes a toast shown from a background thread just before it. While such a background show is still on its way to the main thread, other calls from the main thread wait behind it too, so they take effect a moment later. (#99)
- While `pauseAll()` is in effect, toasts that come in from the queue start paused, and a touch release on a card no longer restarts its timer. (#99)
- Raising `maxVisible` with `ToastStack.configure()` shows the toasts waiting in the queue at once. (#99)
- `ToastStack.dismiss(id)` without a `hostTag` finds the toast on any host, not only the most recent one. (#99)
- The auto overlay stays above views added to `android.R.id.content` later, such as a fragment. (#99)

## 1.6.0 (2026-11-08)

### Behavior changes

- The icon has its own column again, centred on the header: the title, or the message when there is no title. Header text wraps beside the icon and never goes under it. The icon is 24 dp and no longer grows with the font size; a custom icon can be up to 28 dp. (#87)
- A toast with a title shows its message below a thin line, at the full width of the card, starting under the icon. With no title, or a blank message, there is no line. (#87)
- Action and close buttons sit in the header row, so the message below can use their width. (#87)
- Screen readers read the same text as before. The inline icon and its two stand-in characters in the text are gone. (#87)

## 1.5.0 (2026-10-20)

### Behavior changes

- The icon is now part of the first text line (the title, or the message when there is no title), and every other line uses the full width of the card. The icon grows with the font size, so it stays centred on the line. A custom icon is drawn in the same square slot, one text line high, so a bigger one is shrunk to fit. (#74)

## 1.4.1 (2026-10-13)

### Added

- The library is on Maven Central as `com.siliconcircuits:toaststack`, so apps no longer need the JitPack repository. No code changes. (#70)

## 1.4.0 (2026-10-13)

### Behavior changes

- Apps need only compileSdk 35, Android Gradle Plugin 8.6 and Kotlin 2.0. 1.3.0 needed compileSdk 37 and AGP 9.1. (#51)
- Every state change runs on the main thread, and callbacks (`onDismiss`, `onShow`, actions) always run on the main thread. Calls from any thread are safe. A `show()` from a background thread returns its handle at once. (#49)
- While TalkBack is on, toasts do not time out, including new and queued ones. Every toast has a "Dismiss" accessibility action, which sends `DismissReason.CloseButton`. (#48)
- Auto overlay toasts survive rotation and other configuration changes. `destroy()` calls `onDismiss(Programmatic)` for every toast, so `await()` returns. (#47)
- `dismissAll()` also calls `onDismiss` of queued toasts. Handle calls on a queued toast now work. (#46)
- A toast dropped because no host is registered logs one warning under the tag `ToastStack`. (#44)
- Start and End positions sit on the correct side in RTL layouts. (#52)
- An urgent toast no longer pushes the stack past `maxVisible`. (#53)
- A custom `contentColor` now also colors the title and the icon. (#54)
- Haptics use the view haptic API ("reject" for errors and warnings, "confirm" for success). The library no longer asks for the VIBRATE permission, so apps lose it from their merged manifest unless they declare it. (#56)
- The screen reader labels, the close button label and the repeat count are string resources an app can translate. The type icon no longer has its own label, so TalkBack reads the card once. (#57)
- A toast sound is held back while Do Not Disturb holds back interruptions, as the README already said, and plays as a notification sound. (#61)
- `maxVisible` below 1 now throws `IllegalArgumentException` in `configure()`, `ToastStackState` and `rememberToastStackState()`, instead of sending every toast to the queue. A NaN progress counts as 0. Deduplication no longer keeps a time per message for the life of the process. (#63)

### Added

- `ToastStack.configure(autoOverlay = ...)` leaves chosen Activities out of the auto overlay. A hand-placed host with the default tag next to the overlay logs one warning. (#65)
- `ToastStack.show()` and `showAndAwait()` take every per-toast option: animation, custom icon, haptic, sound, `soundUri` and priority. (#50)
- `ToastHandle.withSecondaryAction()`, and builder properties for priority, custom icon, `soundUri` and the secondary action. (#50)
- `onDismiss` on the typed string helpers and the ViewModel helpers. (#50)

### Fixed

- The auto overlay keeps its host when another Activity closes, for example after a back press or a splash screen. (#44)
- The auto overlay no longer crashes an Activity that never calls `setContentView`. (#45)

### API

- `ToastStackInitializer` is internal. AndroidX Startup still finds it. (#55)
- `ToastData`'s constructor and `copy()` are internal. Only the library creates toasts. (#55)
- Deprecated: `ToastData.offsetX` and `offsetY` (#50), `ToastStackConfig`, `rememberToastStackState(config)` and `WithToastStack` (#55).
- The library exposes Compose runtime, ui, foundation, foundation-layout, animation-core and lifecycle-viewmodel as `api` dependencies, since their types appear in its public API. (#55)
- New parameters change JVM signatures: `ToastStack.show` and `showAndAwait` (animation, custom icon, haptic, sound, `soundUri`, priority), `ToastStackState.show` (`soundUri`), `ToastStackState.showAndAwait` (custom icon, haptic, sound, `soundUri`, priority), and `onDismiss` on the typed string and ViewModel helpers. Calls with named arguments and a trailing `onDismiss` lambda keep compiling; an `onDismiss` passed by position inside the parentheses does not. (#50)

## 1.3.0 (2026-09-24)

### Behavior changes

- The auto overlay reads `maxVisible`, position, duration, swipe, animation, the dedup window and the repeat count from `ToastStack` each time a toast is shown, so a later `configure()` call reaches an Activity that is already open.
- `ToastStack.show()`, `showAndAwait()` and `ViewModel.showToast()` use the host's default duration and position when none is given. They used to force `Short` and `TopCenter`.
- `build { }` and `buildToast { }` start from the host defaults, and `buildToast { }` keeps actions, animation and the other builder fields it used to drop.

## 1.2.0 (2026-09-24)

### Behavior changes

- A duplicate of a card on screen restarts its auto dismiss timer and adds one to its repeat count, shown as "(xN)" after the message. A duplicate of a queued toast adds to that toast's count.
- The deduplication window counts from the last repeat, not the first show.

### Added

- `deduplicationWindowMs` and `showRepeatCount` on `ToastStack.configure()`, `rememberToastStackState()` and `ToastStackConfig`.

### API

- `ToastData` has a new `repeatCount` field, and `ToastStack.configure()`, the `ToastStackState` constructor and `rememberToastStackState()` take the new parameters. These change JVM signatures.

## 1.1.0 (2026-09-22)

### Behavior changes

- Toast colors follow the app's `MaterialTheme` by default (`ToastColorSource.AppTheme`). Pass `ToastColorSource.Library` to keep the fixed colors of 1.0. If no `theme` is passed to `configure()`, the auto overlay uses `Library` and logs one warning.

### Added

- `ToastColorSource`, and `colorSource` and `theme` on `ToastStack.configure()`.

### API

- `ToastStackDefaults.styleForType()` and `ToastStackHost()` take a `colorSource` parameter, and `ToastStack.configure()` takes `colorSource` and `theme`, with no overloads for the old signatures.
