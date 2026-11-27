# Change Log
All notable changes to this project will be documented in this file.
This project adheres to [Semantic Versioning](https://semver.org/).

## Mercurio (unreleased)

The seals of one kintsugi pass, by pull request number. The entries below are upstream ConnectBot's.

### Added
- Launcher taps: an intent with a herdr-core terminal's address and the machine's tailnet names (`HERD_HOSTS`), and no host id, opens that terminal's watch view on the saved host of that machine, so a launcher's agent tiles open in Mercurio (#350)
- Console: one finger across a watched herdr-core terminal opens the next (left) or previous (right) herdr-core terminal in the Inbox order (a Herdr session's agents are not in it), with its place at the start of the title's second line ("3 of 9 · space · host"), a hint (on the console that opens) and a haptic tick; it stops at the ends
- Console: an Inbox icon key in the compose box row, beside Esc and Tab, on every key page, opens the Inbox in one tap, whichever way the console was opened, also while the top bar is hidden; it shows while the Inbox is on. The Needs you long press now leaves the console off the back stack too
- Inbox: a herdr-core row names its role (its `ormus.title` label, else its terminal name, else its tab), and a terminal that other terminals name as their parent is marked Orchestrator; the search and Jump find a row by its role or its terminal name, and the search also finds a marked row by the word Orchestrator
- Inbox: a star on each herdr-core row pins or unpins it in one tap (a swipe on an unread row marked it read first, so a pin took two)
- Console: the menu of a console that watches a herdr-core terminal has Pin to Inbox and Unpin, the Inbox's own pin
- Inbox: a Settings gear on the top bar, so Settings is no longer reached only from the Hosts screen
- Inbox and Spaces: one shared top bar, after the Herdr app's: the Inbox icon at the left goes home, a centred title, and the Settings gear (Spaces had none); no back arrow, Back is the system's
- Unblock: the Inbox key Unblock (N) and a swipe on the home open the questions store's open asks one at a time, and one tap answers a single-choice ask (#266)
- Inbox: helper terminals fold under their parent row (#290)
- Spaces: each tab tile shows its name and its agent's state (#294)

### Changed
- Notices: a Finished notice makes no sound, and two or more fold into one silent group in the shade; a Needs you keeps its sound and stays one notice per agent. Finished is a new silent channel in Android settings, and the old sounding one is removed (#351)
- Notices: a herdr-core Claude agent's Needs you gets one button per option of its menu (up to three; a permission or a question with picks), each held to the agent's turn and to the menu the notice showed; a plain two-way yes or no keeps Approve and Deny
- Notices: a Needs you says what is needed: collapsed, the agent's question ("Which store should the cache use?"), with its place in the header; expanded, where it is, then the question and every option of its numbered prompt (a question with picks too, not only a yes or no), without the footer under it. A pane with no numbered prompt shows its end as before
- Console: no pill around the key row; the keys sit on the bar, each in its own box, and the compose box keeps its own group
- The Inbox and Spaces log in in the background only to Herdr machines (a saved host that starts Herdr at login, or a machine where a console found Herdr), not to every saved host (#305)

### Fixed
- Notices: a tap on Approve, Deny or an option of a herdr-core Needs you replaces the notice at once with "Sending ..." and no buttons, and a second press of the same question sends no second key (one lock per terminal around read, check and key; the second press says it was already answered)
- Inbox and Spaces: the gear on the top bar opens the settings panel (the theme, the Inbox and herdr-core switches, and an All settings row), as the console's gear does (it opened the full Settings, and the theme was not at hand)
- Console: the Needs you key shows a two-digit count whole at 420 dpi on a 411 dp phone (its side padding is gone; the label was 3 px too wide)
- Inbox: while a console to a machine is open, show the Herd session's fresh herdr-core agents read instead of polling the host a second time (#303)
- Notices: a Needs you marks every cut (the start of a long command above the question keeps its first line and a mark, as the middle of a command already did) and offers no button of any kind (no Approve or Deny either) when it cut what the dialog says, so a button cannot approve a command whose start the notice hid
- Inbox: a console that is still connecting, or that runs nothing, no longer shuts out the Inbox's own login: the Inbox showed only "could not reach the host" until that console was signed in
- Spaces: a console that is still connecting, or that has dropped, no longer shuts out the Spaces list's own login: the machine showed only "could not reach the host" until that console was signed in
- Herdr terminal: a one-finger drag up or down always scrolls; the fast flick that switched workspace is gone (two fingers up or down still switch it), and the swipe hint names the two-finger moves
- Notices: no option button grants a standing permission ("Yes, and don't ask again", "allow all edits during this session", "use auto mode"): the text stays in the notice and the option is picked in the terminal
- Inbox and Spaces: the background login of a machine offers a key the host refused once, not once per saved login (five saved logins of one machine made five connections and five failed attempts for one refused key)
- Inbox and Spaces: a login that failed to connect is tried again after a short wait (5 s, doubling to 30 s) instead of 30 s; a login the host refused still waits 30 s
- Herdr terminal: a one-finger drag that leans up to 45 degrees from the vertical now sends its wheel notches to a program that asked for the mouse (a drag leaning more than about 27 degrees sent none, and a thumb often drags at that slant)
- Free the slash refresh guard on cancel or an unexpected failure (#284)
- Lint errors fixed, and lint now fails on any error (#285)
- Probe a host without herdr-core only every 5 minutes, not on every read; say the Inbox logs in to saved hosts (#286)
- A herdr-core Needs you notification opens that agent's terminal (#287)
- Probe a stale shared link before a console logs in again (#288)
- An agent console opens with the keyboard down (#289)
- An armed Ctrl or Alt is spent on every key but a text macro, and shows on every page (#291)
- Paste a photo: pick any photo, stage it in a private folder, scale it to fit, show failures (#292)
- Key bar: PgUp, PgDn and S-Tab labels, a slot-wide decode that never drops a key, larger dot hit boxes (#293)
- Inbox: show Loading until each machine answers, a line for a failed or silent read, and keep a write's change when a late poll lands (#295)
- The compose field keeps its unsent text per terminal (#296)
- Inbox, Spaces and the bottom bar log a usage id for each action (#297)
- Approve and Deny answer only the yes-or-no prompt the notification showed, and refuse otherwise (#298)
- A pasted photo that is scaled down keeps its EXIF orientation: a sideways camera photo no longer arrives sideways
- Removed the unused READ_MEDIA_IMAGES and READ_EXTERNAL_STORAGE permissions: the photo picker needs none
- Key bar: a slow, short swipe from a key turns the page (a fifth of the bar is enough; it took half)
- Push watcher: a core push that failed is sent again to the endpoints that failed (after 5, 15 and 45 s), while its alert still holds; a 4xx refusal is not
- Push: a new question on a pane whose earlier notice still shows (answered elsewhere, never cleared) sounds again; only the same block's own update stays quiet
- Push: the phone writes its push address into a host once herdr-core answers there, not only the old Herdr TUI (a herdr-core host got none since the TUI was removed)
- Push watcher: it writes a state file (`~/.local/state/mercurio/push-watch.json`), `--check` exits non-zero when it is deaf or has no endpoints, and the unit starts it with `--core --hc` under a systemd watchdog the process feeds while its core thread makes progress (a stuck one is restarted; a deaf one shows in `--check`)
- Push watcher: it writes a state file (`~/.local/state/mercurio/push-watch.json`), `--check` exits non-zero when it is deaf or has no endpoints, and the unit starts it with `--core --hc` under a systemd watchdog the process feeds itself (a deaf watcher shows in `--check`, it is not restarted)
- Push watcher: it writes a state file (`~/.local/state/mercurio/push-watch.json`), `--check` exits non-zero when it is deaf or has no endpoints, and the unit starts it with `--core --hc` under a systemd watchdog fed only after a parsed heartbeat
- Push: a block answered elsewhere takes its Needs you down: the watcher pushes `cleared` when a terminal it announced leaves blocked, and the phone cancels that terminal's notice (a second prompt in the same turn within 20 s now pushes too)

## [1.10.9][1.10.9]

### Fixed
- Match stored SSH key types and Java provider algorithm names case-insensitively, while preserving case-sensitive SSH wire algorithm matching

### Translations
- Update translations

## [1.10.8][1.10.8]

### Added
- Make JSON import permissive, ignoring newer schema versions and unknown fields instead of failing
- Hook up keep screen on preference in console screen (fixing a regression in Compose migration)
- Restore URL scanning in console screen using termlib API
- Display server authentication banners, including safely linkified URLs, during "none" authentication
- Apply app-specific terminal shortcuts to input from software keyboards

### Fixed
- Expand known RSA host keys to also support SHA-2 algorithms (`rsa-sha2-512`, `rsa-sha2-256`) so servers that no longer support the older `ssh-rsa` algorithm can still negotiate successfully
- Fix punctuation matching for machine-translated strings and clean up translations (thanks @segfault-bilibili)
- Fix copying and exporting Ed25519 private keys in OpenSSH and PEM formats (thanks @Moret84)
- Avoid showing a duplicate `SHA256:` prefix in host key fingerprints
- Improve authentication banner layout so longer content has enough space

### Changed
- Clarify nickname behavior in host editor: expand host/port fields and only synchronize nickname with host/user details if they match "quick connect", avoiding synchronization when advanced options are expanded
- Update target SDK to 36 and compile SDK to 37

### Dependencies
- Bump dependencies (termlib to 0.1.0, sshlib to 2.2.48, Compose BOM, Gradle wrapper to 9.5.1, KSP, Spotless, Kotlin compiler plugin, actionlint, and other libraries)

## [1.10.7][1.10.7]
### Added
- Downloadable language packs to reduce install size; users can also download languages from Settings
- Source address field for port forwards
- Import private key from clipboard via text dialog
- Edit key nickname at import time
- Context menu paste in console screen

### Fixed
- Double press on special keys
- Disconnect host when deleting it
- Telnet connections no longer crash the app when violating internal contracts
- Warning shown when notification permission is denied, explaining background connection loss
- Scroll position no longer drifts when new output arrives while scrolled up in history
- Enter key now works correctly when typed as a newline character from some IMEs
- Clear scrollback (ESC[3J) now works correctly

### Changed
- Terminal rendering performance improved by only redrawing changed rows and aligning updates with vsync

## [1.10.6][1.10.6]
### Fixed
- Better network connection tracking for reconnects
- Japanese translation corrections
- More efficient terminal updates
- Support IMEs that use ACTION_MULTIPLE
- Respect Delete/Backspace key preference

## [1.10.5][1.10.5]
### Fixed
- Fixed the top bar appearing when touching terminal keys
- Added back some haptic feedback to arrow terminal keys
- Disconnect dialog now has a policy to only show when needed
- Only open URLs for destinations safe to open
- Console screen does not interpret touches as copy
- Dead key handling for hardware keyboards

### Added
- Double-click on console screen to select by word
- Context menu for copy button on console screen

### Changed
- Updated French translations (thanks @grenagt)

## [1.10.4][1.10.4]
### Fixed
- Console insets for API 29 were too large
- Encrypted keys now have password prompts
- Long pastes no longer drop characters
- Gaps in background at certain sizes
- External keyboards now work with non-US keymaps

### Added
- More character encodings in Profiles

## [1.10.3][1.10.3]
### Fixed
- More input fixes; all soft keyboards seem fixed
- Home key mapping corrected
- Legacy migration more tolerant of NULLs in database
- System bar color fixed in older API versions
- Color schemes update in profile editor after adding new scheme
- No crash when no https:// handler on device (e.g., Zebra devices)

### Changed
- Auto-correct disabled on custom font field

## [1.10.2][1.10.2]
### Fixed
- Control and other meta modifiers from IMEs are now working again

### Changed
- URL highlight from bare text disabled until fixed
- Bold-as-bright enabled by default (by nindanaoto)

## [1.10.1][1.10.1]
### Added
- Ability to select light/dark theme in settings
- More clickable URLs

### Fixed
- Non-ASCII characters (e.g., üé) can be typed again
- SSH host key rotation for RSA keys no longer crashes
- URLs with no handlers no longer crash

## [1.10.0][1.10.0]
### Added
- Complete rewrite the of the UI using Jetpack Compose
- Support for Biometric authentication for SSH keys (by nindanaoto)
- Support for ProxyJump (jump hosts) and chained jump hosts (by nindanaoto)
- Support for OSC 52 clipboard operations (by nindanaoto)
- Support for OSC 9;4 progress reporting (by nindanaoto)
- Downloadable fonts and local font support (by nindanaoto)
- Profile system for bundling terminal settings (by nindanaoto)
- Host configuration export/import via JSON (by nindanaoto)
- Support importing Ed25519 keys from PKCS#8/PEM format (by nindanaoto)
- Customization for shortcuts
- Dynamic colors support in theme
- IPv4/IPv6 setting for Hosts (by ppb2020)
- Optional biometric/PIN authentication on app launch
- OSC 8 hyperlink support
- In-app language switching in Settings
- Save login password per host
- Duplicate host option in host list context menu

### Changed
- Migrated database to Room
- Converted build system and codebase to Kotlin
- Updated terminal library; now using ConnectBot's termlib (w/ libvterm)
- Updated to new SSH library; now supports Post-Quantum Cryptography ML-KEM
- Public Key list now uses a FAB menu
- Allow multiple known keys per host to support key migration
- Color scheme settings moved under Profiles
- Network status messages shown as top banner (Snackbar) instead of terminal output
- Resizable floating text input dialog with various improvements
- ProxyJump now uses the jump host's own profile for host key verification

### Translations
- Update translations
- Localize color schemes, fonts, profiles, and more
- Support system per-app language settings

### Dependencies
- Update dependencies

## [1.9.13][1.9.13]
### Added
- Add database foreign key constraints with cascade deletes (by Steffen Heil | secforge)
- Add support for ChaCha20 cipher

### Changed
- Update targetSdkVersion to 35
- Convert the build system to Kotlin
- Opt out of edge-to-edge display for now

### Fixed
- Make PromptHelper more reliable

### Translations
- Update translations

### Dependencies
- Update dependencies

## [1.9.12][1.9.12]
### Changed
- Updated to API 34
- Set foreground service type to "remote messaging"

## [1.9.11][1.9.11]
### Fixed
- Fix Persistent notification no longer working (#1352) (by rcheze)

### Added
- Allow connecting to IPv6 Link-local addresses (by Antonis Kanouras)

### Changed
- Update to a newer sshlib with fixes for EdDSA providers in Google Play Services
- Configure Ed25519 key generation to use 255 bits
- Add reference to monochrome icon (by Niklas Höher)
- Improve Proguard rules by ignoring `@Nullable` annotations
- Upload native debug symbols during build
- Pin GitHub Actions to use macOS 13 to avoid emulator issues
- Pin all used GitHub Actions for improved security and reproducibility
- Improve and update CI/CD workflows

### Translations
- Add Turkmen translations
- Automated translation imports from Launchpad
- Fix translations export tool

### Dependencies
- Update dependencies

## [1.9.10][1.9.10]
### Fixed
- Allow underscores in the hostmask (by Brian J. Murrell)
- Fix click failure for emulated keys on Android > 12 when scrolling to max position (by Andreas Richter)
- Fix accidental size bloat in Play Store release build
- Fix issues with the remote signing workflow in CI/CD

### Changed
- Update sshlib to 2.2.22 for mitigation against the Terrapin attack
- Update sshlib to 2.2.23 to fix transitive dependencies from Tink
- Update the Android SDK to the newest version (targetSdkVersion 33)
- Update Android Gradle Plugin to 7.2.2
- Improve build configuration
- Improve CI/CD workflows
- Update translations installation workflow

### Added
- Monochrome app icon support (by JFronny)

### Translations
- Automated translation imports from Launchpad

### Dependencies
- Update dependencies

## [1.9.9][1.9.9]
### Fixed
- Fix text selection for certain font sizes (by Pavel Roskin)
- Fix lint warnings (by Hannes Achleitner)

### Changed
- Simplified code (by Hannes Achleitner)
- Update to Gradle 7.2
- Set compileSdkVersion to 31
- Simplify NDK (by Hannes Achleitner)
- Move to upstream android-emulator-runner
- Exclude accessibility testing (related to Espresso dependency update)

### Translations
- Updated some Finnish translations (by Perry Thompson)
- Automated translation imports from Launchpad
- Translation infrastructure updates (export with new CLDR, use new plurals from CLDR)

### Dependencies
- Update dependencies

## [1.9.8][1.9.8]
### Fixed
- Issue on some MediaTek phones where arithmetic errors show up
  when connecting using Ed25519.

## [1.9.7][1.9.7]
### Fixed
- Added support for rsa-sha2-512 by updating sshlib

## [1.9.6][1.9.6]
### Fixed
- Fixed crash when using tmux

## [1.9.5][1.9.5]
### Fixed
- This fixes an incompatibility with OpenSSH 7.8

## [1.9.0-alpha1][1.9.0-alpha1]
### Changed
- Major Material Design overhaul of UI.
- Improved cut-and-paste interface.

### Added
- Tabs are now used on large screens.
- Keyboard shortcuts and EULA in help menu.
- Terminal mouse support including mouse wheel.
- Full IPv6 host support.

### Removed
- No more intro wizard on first start.
- No more outdated physical or virtual keyboard instructions.

## [1.8.6][1.8.6] - 2015-08-24
### Fixed
- Crash due to no grantpt symbol in newer NDK was fixed.

## [1.8.5][1.8.5] - 2015-08-11
### Added
- Mouse support for right click and selection and mouse wheel
  (third button) to paste.
- Hot keys for keyboard including Ctrl - and Ctrl + for decreasing
  and increasing font resolution and Ctrl Shift V for pasting.
- Running notification now has a "disconnect all" button to
  quickly close all connections.
- Support for all ABIs including x86, MIPS, aarch64.

### Changed
- Default RSA key size is now 2048 bits.
- New soft keypad including directional arrows.
- Moved from ViewFlipper to ViewPager for better swipe handling in
  the console.

### Fixed
- Pubkeys now have the correct strength listed in the pubkey list.
- EC key operations would fail on some devices.
- Connecting to a host from the host list no longer asks which
  app you want to use.
- The text in the entropy gathering dialog is now scaled correctly.
- Touch slop was not correctly scaled when determining dragging.

## [1.8.4][1.8.4] - 2015-04-19
### Fixed
- Key exchange and host key algorithm preference order was not being
  respected.
- ECDH would sometimes fail because the shared secret would be encoded
  as a negative integer.
- DSA host key support was broken from the beginning of the v1.8 series.
- Connections would sometimes close when leaving ConnectBot.
- Telnet port range too high will no longer cause crashes.

### Added
- More context is given for failures to connect via SSH which should
  reveal why a host might be incompatible with ConnectBot.
- SSH key exchange algorithm will now be printed upon connection.
- All addresses for a particular host will be tried when connecting
  (including IPv6).

## [1.8.3][1.8.3] - 2015-04-02
### Fixed
- Only enable EC support when the device supports it.
- Default font size scales with the device display density.
- Color picker scales correctly depending on device density.
- Color picker color numbers are now localized


[1.10.9]: https://github.com/connectbot/connectbot/compare/v1.10.8...v1.10.9
[1.10.8]: https://github.com/connectbot/connectbot/compare/v1.10.7...v1.10.8
[1.10.7]: https://github.com/connectbot/connectbot/compare/v1.10.6...v1.10.7
[1.10.6]: https://github.com/connectbot/connectbot/compare/v1.10.5...v1.10.6
[1.10.5]: https://github.com/connectbot/connectbot/compare/v1.10.4...v1.10.5
[1.10.4]: https://github.com/connectbot/connectbot/compare/v1.10.3...v1.10.4
[1.10.3]: https://github.com/connectbot/connectbot/compare/v1.10.2...v1.10.3
[1.10.2]: https://github.com/connectbot/connectbot/compare/v1.10.1...v1.10.2
[1.10.1]: https://github.com/connectbot/connectbot/compare/v1.10.0...v1.10.1
[1.10.0]: https://github.com/connectbot/connectbot/compare/v1.9.13...v1.10.0
[1.9.13]: https://github.com/connectbot/connectbot/compare/v1.9.12...v1.9.13
[1.9.12]: https://github.com/connectbot/connectbot/compare/v1.9.11...v1.9.12
[1.9.11]: https://github.com/connectbot/connectbot/compare/v1.9.10...v1.9.11
[1.9.10]: https://github.com/connectbot/connectbot/compare/v1.9.9...v1.9.10
[1.9.9]: https://github.com/connectbot/connectbot/compare/v1.9.8...v1.9.9
[1.9.8]: https://github.com/connectbot/connectbot/compare/v1.9.7...v1.9.8
[1.9.7]: https://github.com/connectbot/connectbot/compare/v1.9.6...v1.9.7
[1.9.6]: https://github.com/connectbot/connectbot/compare/v1.9.5...v1.9.6
[1.9.5]: https://github.com/connectbot/connectbot/compare/v1.9.4...v1.9.5
[1.9.0-alpha1]: https://github.com/connectbot/connectbot/compare/v1.8.6...v1.9.0-alpha1
[1.8.6]: https://github.com/connectbot/connectbot/compare/v1.8.5...v1.8.6
[1.8.5]: https://github.com/connectbot/connectbot/compare/v1.8.4...v1.8.5
[1.8.4]: https://github.com/connectbot/connectbot/compare/v1.8.3...v1.8.4
[1.8.3]: https://github.com/connectbot/connectbot/compare/v1.8.2...v1.8.3
