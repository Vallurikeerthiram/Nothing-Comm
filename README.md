# Nothing OS Dialer (VoidCaller v2)

Custom OEM-grade Nothing OS Phone, In-App Contacts & In-Call Dialer (`tech.nothing.dialer`) engineered for **Nothing Phone (3a)** (`Nothing/Pacman/Pacman:16`).

## v2 Release Highlights
- **Pure OLED Black Interface & Direct Top-Right Settings Action**:
  - Clean distraction-free `#0B0B0C` pitch-black interface.
  - Removed the redundant 1-item 3-dot dropdown menu; tapping the top-right header action button now navigates directly to **Settings** with a smooth slide-and-fade transition.
- **Dialpad Top Navigation Bar & Buttery-Smooth Screen Transitions**:
  - Added a dedicated top navigation bar on the Dialpad with a `←` back button (matching Search), editorial title, and quick Search / Settings actions.
  - Spring/deceleration transitions (`DecelerateInterpolator` / `OvershootInterpolator`) across Home, Dialpad, Search, In-App Contact Profile, and Settings.
- **100% Built-In Native In-App Contact Profile & Editor (Zero External App Choosers)**:
  - Tapping any profile avatar (`DotMatrixAvatarView`), tapping `Contact` inside an expanded call card, or selecting a contact in Search opens the built-in **In-App Contact Profile (`MainTab.CONTACT_PROFILE`)** page directly inside Nothing Dialer—never triggering an external "Open with Google Contacts" chooser.
  - Full in-app contact creation, editing, deletion, and "Add to existing contact" picker synced across active Google accounts on the device.
- **Haptic Detent + Bouncy Spring Card Swipes**:
  - Swiping a call card left (`Call`) or right (`Message`) triggers a crisp haptic detent vibration (`vibrateThresholdDetent()`) the instant the activation threshold (`74dp`) is crossed, pops the vector action badge with `OvershootInterpolator`, applies rubber-band resistance past the threshold, and snaps back with a bouncy spring animation (`OvershootInterpolator(2.35f)`) upon release.
- **In-Place Animated Card Expansion with 3 Clean Vector Actions**:
  - Expanding a call card animates height smoothly in-place via `ValueAnimator` (zero `ScrollView` rebuild stutter) and presents 3 balanced vector action pills (`Message`, `Call`, `Contact` / `Save`) plus per-contact call history. (`Block` remains accessible via long-press on any card or inside the In-App Contact Profile).
- **100% Professional Custom Vector Iconography (`NothingVectorIconView`)**:
  - Removed all emojis across cards, pills, dialogs, and headers in favor of custom `Canvas`-drawn geometric vector icons (`ICON_MESSAGE`, `ICON_CALL`, `ICON_USER`, `ICON_USER_PLUS`, `ICON_BLOCK`, `ICON_TRASH`, `ICON_COPY`, `ICON_EDIT`, `ICON_SYNC`, `ICON_SETTINGS`, `ICON_CHECK`, `ICON_BACKSPACE`).
- **OEM Instant Launch (No Splash Icon Page), Strict Portrait Lock & Anti-Hibernation Live Sync**:
  - Custom `Theme.NothingDialer.OEM` (`windowSplashScreenAnimatedIcon=@drawable/empty_splash`) eliminates the Android 12+ startup splash icon screen for an instant OEM launch, and pressing Back on the home screen keeps the warm view hierarchy in memory (`moveTaskToBack(true)`).
  - Locked strictly to Portrait orientation (`android:screenOrientation="portrait"`).
  - Whitelisted from battery optimization/hibernation (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` + `deviceidle whitelist` + `RUN_IN_BACKGROUND`) with diff-checked background `Executor` live refresh (`reloadDeviceDataAsync`) that preserves scroll & expansion state without UI glitches.

## Build & Install
```powershell
.\gradlew.bat assembleDebug
adb install -r -g app\build\outputs\apk\debug\app-debug.apk
adb shell cmd role add-role-holder android.app.role.DIALER tech.nothing.dialer
adb shell dumpsys deviceidle whitelist +tech.nothing.dialer
```
