# Appearance setting: build spec

Settings → Display offers **Automatic** (the default), **Light** and **Dark**.

## Row

- Settings → Display gets a new row **Appearance** between Language and Hide amounts. The order becomes Bitcoin unit, Currency, Language, Appearance, Hide amounts.
- Icon: a half-filled circle. On iOS that's SF Symbol `circle.lefthalf.filled`; on Android, the nearest equivalent in the existing settings icon set, or a small vector of the same shape.
- The value reads "Automatic", "Light" or "Dark".
- A tap opens the Appearance sheet as a root sheet, like Bitcoin unit, Currency and Language (iOS `SettingsRootSheet`, Android's root `sheet` key). Wide windows (Duo open or half-open, Fold open, iPad) show it in the trailing pane, as the other root sheets do.

## Sheet

- The Appearance sheet has a close button, a glass switch and an Automatic row. The switch shows the active theme even when Automatic is on. Light is on the left and Dark on the right.
- Tap the switch or drag its thumb across the midpoint to pick the opposite theme and turn off Automatic. The moon closes into a thin gold ring with a glint at two o’clock. The ring becomes the sun as daylight spreads from the center. The reverse transition follows the same path.
- Turn on Automatic to follow the phone. Turning it back off restores the last manual choice in this sheet, or keeps the current theme if there was no manual choice.
- The Automatic row shows “Now light · follows your phone” or “Now dark · follows your phone” while enabled, and “Always light” or “Always dark” otherwise.
- Screen readers announce the current theme and expose a single action to change it. Automatic has its own switch.

## Picking

- A pick plays a selection haptic, saves the choice and re-themes the app.
- **The sheet stays open** after a pick so you can compare. This differs from the other pickers, which close themselves.
- **The circle reveal:** when the colours on screen actually change (for example Automatic → Light while the phone is light changes nothing), the new theme grows out of the switch’s centre in a circle until it covers the window. It takes about 560 ms with an ease-out curve (cubic-bezier(.3,.7,.2,1) in the prototype). Under it, the old appearance is a frozen snapshot of the window taken just before the change. The live UI underneath is already in the new theme and stays interactive. Ignore further taps while a reveal is running, or let a new one replace it cleanly. Never stack snapshots.
- **Reduce Motion** (iOS) or animations off (Android `ANIMATOR_DURATION_SCALE` = 0, or the platform's reduce-motion check the app already uses): a 200 ms cross-fade instead, or an instant change when animations are off.
- On wide windows, the reveal still starts at the switch and covers the whole window, both panes.

## What changes

- **The app:** the choice covers every screen, sheet, alert, menu, the status bar and (on iOS) the keyboard.
- **iOS:** set `overrideUserInterfaceStyle` (`.unspecified`, `.light`, `.dark`) on the app's windows, not SwiftUI's `preferredColorScheme`, so presented controllers, alerts and the keyboard follow. Apply the stored choice before the first frame, so a relaunch in Dark never flashes light. Apply it to windows created later too (new scenes on iPad, and any `UIWindow` the app makes).
- **Android:**
  - `NoahTheme` resolves dark from the stored choice: Automatic means `isSystemInDarkTheme()`.
  - Apply the choice to the platform too: `UiModeManager.setApplicationNightMode` on API 31+, and `AppCompatDelegate.setDefaultNightMode` if the app uses AppCompat. Use whichever the app's activity setup supports, so dialogs, system-bar icon colours and the splash on API 31+ match.
  - Apply it before `setContent`, so a relaunch doesn't flash. A configuration change from a pick must not lose wallet state, the open sheet or the scroll position. Prefer re-theming in place over recreating the activity.
- **What stays on the phone's setting:** home-screen widgets, notifications, the launch screen on iOS and pre-31 Android, and the share sheet's own chrome (the system draws them).
- **Automatic** keeps following the phone live, as today.

## Storage

- One new native-only value, with the same key and the same strings on both platforms: `automatic`, `light` or `dark`. Missing or unknown means `automatic`.
- Store it next to the other display preferences in each platform's settings store. Nothing to migrate: RN never had the setting, so RN-migrated and earlier native wallets open on Automatic, exactly as today.
- It's a phone preference like Language, so it **survives Delete wallet**. If the settings store is cleared on delete, keep this value or put it where Language lives.

## Tests

- **Unit:** parsing (missing, unknown, each value) and resolution (Automatic + system dark → dark, and so on).
- **Screenshot fixtures:** the sheet in light and dark, with each choice selected, on a phone and a wide pane.
- **Device:**
  - Pick Dark with the phone light: Home's background is black.
  - Relaunch: still dark, with no light flash.
  - Pick Automatic, then switch the phone to dark and back: Noah follows.
  - Pick Light with the phone dark: alerts and the keyboard (iOS) are light.
- **Upgrade path:** an RN-migrated fixture and an existing native wallet both reach Home on Automatic.
- **Devices:** iPhone 17 (iOS 27.0), iPhone Duo (iOS 27.1) folded, half-open and open, an Android phone AVD and a Pixel Fold AVD. Light and dark on each. Pose changes keep the sheet and the choice.
