# Mercurio

Mercurio is an Android console for driving AI coding agents that run on your
own machines. It connects over SSH, works with [Herdr][herdr] on the host, and
puts the keys, notifications and approvals for agents such as Claude Code and
Codex on a phone.

Mercurio is a fork of [ConnectBot][connectbot], the Android SSH client by Kenny
Root and contributors. The SSH stack, the terminal emulator and host and key
management come from ConnectBot. Mercurio is maintained by
[Ormus Solutions][ormus].

## What it does

### Terminal and input

- **Compose bar.** A box under the terminal with Esc, Tab, an Inbox key (an icon,
  shown while the Inbox is on, on every host and every key page), a text field for the
  keyboard or the phone's voice input, and one ⏎ key that sends the field's text
  and then Enter, or Enter alone when the field is empty. Unsent text stays
  with its terminal: leave the console and open the same terminal again and
  the field still holds it. It is kept in memory only, so closing the app
  drops it. The Inbox key goes to the Inbox in one tap, whichever way the console was
  opened (the Inbox, Spaces, the hosts or a notice) and also while the top bar is hidden.
  The console leaves the back stack, so Back from the Inbox is the hosts home; the
  session stays connected, and its row in the Inbox opens it again.
- **Key bar.** One row at the bottom, paged: swipe it to turn the page (a slow
  swipe needs a fifth of the bar), one dot per page. Page 0 is the bar's own: PgUp, PgDn (hold to repeat), Herdr, ⋯, Chat
  and Needs you. Needs you shows how many agents wait for you in every Herdr
  session, in gold while any does; a tap jumps to the next one, cycling, and a
  long press (or a tap with none waiting) opens the Inbox, or the Agents board
  when the Inbox is off or this session is not on Herdr. The pages after it are your own keys: five to a page,
  the Herdr app's set by default (Esc, Ctrl, Alt, Tab, S-Tab, arrows with a
  swipe for one arrow per step, Ctrl+C, Home, End and more) and a Space key. Ctrl and Alt arm
  the next key, or stay on with a long press; a gold mark at the end of the dots
  shows them on every page. Edit the pages in the console's Settings panel
  (gear), under Key bar, or turn the pages off there and the bar keeps its single
  row; Compose bar there holds Enter starts a new line.
- **Tray.** ⋯ or a swipe up on the bar opens more keys above it: arrows, jump to the
  latest output, Mode, clear the typed line, the read view, copy the latest
  URL (hold it to open the URL instead, whole even when it wrapped at the screen
  edge), copy the agent's last reply, paste a photo, Herdr's sidebar and
  the slash menu.
- **Read view.** Recent output in a full-screen view you can scroll and select.
  On a Herdr host it reads the focused pane with `herdr pane read`.
- **Draft view.** The text input button opens the whole draft in a large view,
  so a long dictated message can be read before it goes out.
- **Slash menu.** The agent's built-in slash commands (Claude Code, Codex,
  Grok) and your own commands and skills, read from the host.
- **Command palette.** One search over every action, from the console menu.
- **Paste a photo.** Opens the system photo picker, uploads the chosen image to
  a private folder on the host (`~/.cache/mercurio-pastes`, owned by you, mode
  700) over SFTP and puts its path in the text field. On a Herdr-core terminal
  the path is the one `hc put` prints; if that fails, the bar says so. A photo
  over the limit (8 MB for a core terminal) is scaled down and sent as JPEG
  (turned upright by its EXIF orientation), and one that still does not fit
  is refused before any upload. It needs a
  POSIX host with bash: Windows and busybox-only hosts get a message instead.
  The uploaded file is not deleted.
- **Session drawer.** Every open session on every host, with its state and the
  last line of output. Tap the host name or swipe in from the left edge.
- **Machines.** A list of your Tailscale machines, read from `tailscale status`
  on a connected host. One tap connects.

### Herdr

- **Found on any SSH host.** Herdr features turn on once Herdr answers on the
  host. There is no setting for it.
- **Workspace picker.** Connecting to a Herdr host offers its workspaces before
  attaching. The + beside a workspace opens it in a console of its own as well.
- **More consoles.** The session drawer of a Herdr host has Open a workspace:
  every workspace of every running Herdr session. A row opens it in a console of
  its own, and the open consoles stay where they are. Herdr gives each client its
  own workspace, so two consoles can show two workspaces of one session.
- **Consoles on connect.** A host can list the consoles to open when it
  connects, in `~/.config/mercurio/consoles`: one per line, a Herdr session and,
  after a space, the label of a workspace to land on. The first console attaches
  the first line and the others open beside it, with no picker. Sessions that do
  not run are left out; with no list, the picker runs as before.
- **Workspaces.** The host list opens with one key per line of that list, for
  every saved Herdr host that has connected once: named by the session, or by
  the workspace the line lands on. A tap connects the host with that one
  console and nothing else; while the host is connected, the key opens the
  console beside the others, or shows it when it is already open.
- **A tap from the launcher.** A host URI intent with the Herdr extras (the
  pane, the session, the view) may name the agent's machine as the tailnet
  names it (`HERD_HOSTS`: `name,dns,ip`). Mercurio then opens the saved host on
  that machine whose post-login attaches the session, or a plain `herdr` host
  with a console for it, whatever the phone calls the host. When no saved host
  there does either for the tap's account (none at all, or only hosts that run
  something else or attach another session), one is saved from the tap (the
  URI's account, a plain `herdr` post-login, named by the URI's fragment else the
  machine, a free name), so the tap lands on the session and every later tap
  resolves to it; only a tap that is not SSH or names no account or host falls to
  the URI as before.
  A tap on a herdr-core agent carries its terminal address (`CORE_ADDRESS`, with
  `CORE_SPACE` and `CORE_TAB`) beside `HERD_HOSTS`, and no host id: Mercurio opens
  that terminal's watch view, as an Inbox row does, on the saved SSH host of that
  machine (the URI's account and port when it names them; a connected one first,
  then the one used last). It never saves a host for such a tap; with none saved
  there, the URI opens as before.
- **Home feed.** Settings can name the URL of a sessions feed: one JSON
  document that lists every workboard with its machine, Herdr session, agents
  and workspaces. The phone reads it while the host list shows and keeps the
  last read with its time; with no URL set, nothing is read.
- **Workboards.** With a feed, the host list opens with one block per
  workboard (its name, its machine, how many of its agents wait on you) and
  one key per workspace. A tap opens that Herdr session on the saved host the
  machine's names pick, landed on the workspace; a key with no saved host on
  its machine is off and says so. The kept Workspaces keys for workspaces the
  feed already opens step aside; the rest stay beside the blocks. A workboard
  no saved host attaches ends its line with Save: one tap saves a host named
  after the board whose post-login attaches its session, with the account and
  key of the saved host on its machine (else the feed's SSH link for it), so
  the row, the board's keys, the launcher's taps and the Needs you notices all
  meet on it. A board the feed leaves spread over machines (another runs a
  session of the same name) gets one Save key per machine, each naming it.
- **Hosts by place.** A saved host reads, under its nickname, the machine the
  feed or the tailnet names and the Herdr session its post-login attaches
  (`lab · work`, with the port when it is not 22), instead of its address; a
  host nobody names keeps its address. The tailnet names every machine but the
  one its list was read from; the feed names them all. With a Home feed read,
  the rows go by machine, then session, then nickname, unless you sort by
  colour; without one the list keeps its order.
- **Herdr panel.** Every Herdr action, one group at a time, with numbered keys
  for the focused workspace's tabs. Long press a key to hide or change it, or
  add your own keystroke keys.
- **Keys from the host's config.** The prefix and every client key come from
  the host's Herdr config, with Herdr's defaults for anything it leaves out.
- **Gestures.** On the terminal of a Herdr session, one finger across switches
  tabs, two fingers across move pane focus, and two fingers up or down step
  through workspaces. When the host's Herdr client has saved machines, that step
  goes through Herdr's own switcher (prefix+w, an arrow, Enter), so it reaches
  workspaces on the other machines too. A one-finger drag up or down always
  scrolls, however fast. With the mouse on, a drag up to 45 degrees from the
  vertical goes to the program as wheel notches (a drag that leans more across
  than that sends no notch, and one twice as far across as up or down is a tab
  swipe); a pinch still zooms.
- **Herd screen.** Every agent in the session by state (blocked, done, working,
  idle). Tap one to focus its pane.
- **Reattach.** When the Herdr client drops with `lost connection to server`,
  Mercurio runs `herdr` again and the session comes back.

### Inbox and Spaces

- **Inbox.** Every agent of every Herdr machine in one list, in sections by state (Needs
  you, Done, Working, Idle, Unknown) with a search field. A dot marks output you
  have not seen. Helper terminals fold under their parent row, which shows how
  many there are; a tap opens them (they start open while one needs you). A
  herdr-core row names its role under its space name: the terminal's `ormus.title`
  label, else its terminal name, else its tab. A terminal that other terminals name
  as their parent carries an Orchestrator mark, in words, on its own line, which
  TalkBack reads. The search and Jump find a row by its role or its terminal name.
  A role is read once when a terminal first shows and kept while the Inbox is open
  (each time the Inbox opens, its first read asks every terminal once), so a
  refresh runs no more commands than before. A parent's helper count sits at the
  end of the role's line when the role stays whole there, else on the mark's line, or on a line of its own.
  Each section shows three rows and a Show more key. On a herdr-core row, a swipe marks it read,
  pins it or sends Esc (after a confirmation). A star at the right of each herdr-core
  row pins it in one tap, also when the row is unread, and a second tap unpins it;
  it is the same `herdr.pinned` label as the swipe. A pinned row is first in its section.
  A console that watches a herdr-core terminal has the same pin in its menu: Pin to
  Inbox pins the terminal, and Unpin takes the pin off. A plain SSH console and a
  Herdr pane have no pin. The list shows "Loading…" until
  each machine has answered once, and "No agents yet" only after a read that
  came back empty. A machine whose read fails, or gives no answer, shows its own
  line until its next good read. The Inbox and Include herdr-core agents are
  both on by default, and the console's Settings panel switches them. The
  home's bottom bar shows the Inbox while it is on and Spaces while Include
  herdr-core agents is on. The Inbox and Spaces share one top bar, after the Herdr
  app's: the Inbox icon at the left goes home (the Inbox while it is on, else the
  hosts; on the Inbox it shows as the place you are in and does nothing), the title
  is centred, and the gear at the right opens the settings panel (the theme, the
  Inbox and herdr-core switches, and an All settings row to the full Settings),
  the panel the console's gear opens too. The bar has no back arrow: Back is the
  system's.
- **herdr-core.** With Include herdr-core agents on, the Inbox and Spaces also
  read herdr-core on each Herdr machine. A machine is a Herdr machine when a
  saved host of it starts Herdr at login (a post-login whose command is `herdr`,
  after `exec` or not, or a path to it, with or without `session attach`: a
  command that only has the word herdr in it does not count), or when a console
  to it found Herdr or its Herd session read herdr-core agents: Mercurio then
  remembers the machine in its preferences. It forgets it when herdr-core there
  says it is not installed (command not found), when its saved host is edited
  to start something else, or when its host is deleted. A saved host with a
  plain shell login is not read until you open it once and Herdr or herdr-core
  answers, and the Inbox says so when no Herdr machine is known. A terminal there opens on
  the machine's one shared SSH link when it has one, instead of a login of its
  own; a link that has been quiet is probed first, and a new login is made only
  if the probe fails. The background login tries each saved host of the machine in
  turn, and offers a key the host refused once, not again on the next saved host.
  A login that cannot be made because the connection failed is tried again after a
  short wait (5 s, then 10 and 20 s, at most 30 s; the Inbox polls every 5 s, so its
  tries come at about 10, 25 and 50 s); a login the host refused (no key taken, a
  changed host key) waits 30 s. The Inbox and Spaces read through an open console only while that
  console's SSH session is open and has not dropped; a console that is still
  connecting is passed over, and they read on a login of their own. The Inbox
  also passes over a console that runs nothing. A pin or a mark read that the console gave no answer for is written
  again on that login; an Esc is not, so it cannot reach the agent twice.
  In the console of a herdr-core terminal opened there, one finger moving left opens
  the next herdr-core terminal in the Inbox order and one moving right the previous
  one (as the Herdr tab swipe turns a page); it stops at the first and the last (no
  wrap). The place, for example "3 of 9", is at the start of the title's second line
  ("3 of 9 · space · host"), and a hint with a haptic tick says "Next agent",
  "Previous agent" or, at an end, "No more agents"; the hint of a swipe that opens
  another agent shows on the console that opens.
  Up and down stay the terminal's scroll. The order is the Inbox's (needs you,
  done, working, idle, unknown, each with its pinned rows first), from the machines
  that have a console open, and only herdr-core terminals are in it: a Herdr session's
  agents are not, so a swipe never lands in a Herdr console.
- **Unblock.** With the address of a questions store set in Settings (Home,
  "Questions store"), the Inbox has an Unblock (N) key, N being the open
  questions the view walks, and a swipe from right to left on the home does the
  same: both open a view that shows the questions one at a time. One tap on an
  option answers a single-choice question; Later puts one off. A question that
  takes several answers is answered on the store's page and is not counted. A
  question with no option is counted and shown, with a line that sends you to
  the page. With no address set, the key is not there, the swipe opens nothing
  and no call is made; the key also waits for the store's first answer and goes
  when the store refuses this phone.
- **Spaces.** The herdr-core spaces of each machine, one tile per tab. A tile
  carries the tab's name and, when an agent in it has a known state, its color
  and a mark in the corner (a different shape for each state).

### Notifications and approvals

- **Needs you.** A notification when an agent is blocked on you, and one when
  it finishes, from Herdr's agent state, in the default session and in the
  session the console attached. The title names the agent, the host and, for
  a named session, the session; the text the workspace, the tab and the
  agent's title; a "Needs you" expanded shows the end of the pane, and its
  time is when the agent was first seen blocked. Host rows with the same
  user, host name and port share one notice. Once Herdr answers on a host,
  the terminal's own idle and bell guesses stay quiet for every console of
  that host, including a shell there that runs an agent outside Herdr.
- **Approve or deny.** Answer a blocked Claude Code or Codex agent from its
  notification, on Android 12 or newer. This works with no session open: Mercurio
  logs in with the host's saved key, sends the answer and logs out. The buttons
  show only for a yes-or-no prompt that Mercurio read from the agent's pane, and
  an answer goes only to that prompt: if the agent has moved on, nothing is sent
  and the notification says "Nothing was sent." A tap replaces the notification
  at once with "Sending ..." and no buttons, and a herdr-core question gets one
  answer: a second press of it sends nothing and says it was already answered.
  A notification from an older
  build carries no mark of its prompt, so its answer sends nothing and says
  "Open Mercurio to answer." A notification raised by a push gets its buttons
  when its pane read comes in. Other agents get the
  notification without the buttons. A herdr-core Claude agent's menu gets one
  button per option (up to three: "1. Yes", "2. Yes, but only this file",
  "3. No, ..."), each held to that exact menu. An option that grants more than this one
  action ("Yes, and don't ask again", "allow all edits during this session", "use auto
  mode") gets no button: it stays in the notice's text, and you pick it in the terminal.
- **Push.** While Android has the app frozen, a watcher on the host can wake
  it through [UnifiedPush][unifiedpush] and an [ntfy][ntfy] server you run.
  See [docs/PUSH.md](docs/PUSH.md).

### When something fails

- **Fix prompt.** A failed connection, a Herdr host that does not answer, or a
  failed Herdr action offers Copy fix prompt: the error and its
  diagnostics, with secrets removed, framed as a prompt for a coding agent.

## Requirements

- Android 7.0 (API 24) or newer.
- An SSH server on each host. Telnet hosts also work, without the Herdr
  features.
- [Herdr][herdr] on the host for the agent features. Without it, Mercurio is a
  plain SSH client and the Herdr keys stay dimmed. The key defaults follow
  Herdr 0.9.0.
- For push (optional): an ntfy server you run, the ntfy app on the phone, and
  `python3` on each Herdr host.

## Build from source

Mercurio is not on Google Play. Build it from source:

- A JDK, version 17 or newer.
- The Android SDK. Gradle finds it through `ANDROID_HOME` or `sdk.dir` in
  `local.properties`.
- A full clone with tags. The version name comes from the latest `v*` tag, and
  the versioning plugin fails inside a git worktree.

```sh
git clone https://github.com/Ormus-Solutions/mercurio.git
cd mercurio
./gradlew :app:assembleOssDebug
adb install -r app/build/outputs/apk/oss/debug/app-oss-debug.apk
```

`oss` is the only build flavor. The debug build's application id ends in
`.debug`, so it installs beside a release build.

### Checks

This repo runs no hosted CI. Before a merge, run the gate in a full clone:

```sh
./gradlew testOssDebugUnitTest spotlessCheck :app:assembleOssDebug
./gradlew :app:lintOssDebug
```

Run lint on its own: the lint analyzer can crash when it shares a Gradle run
with other tasks. `:app:lintOssDebug` fails on any lint error; warnings do not.
The release `lintVitalOssRelease` task also aborts on fatal errors. To prove a
change on an emulator, follow
[`.grok/skills/verify-mercurio/SKILL.md`](.grok/skills/verify-mercurio/SKILL.md).

## Host setup

1. Install [Herdr][herdr] on the host and check that `herdr` runs in an SSH
   session.
2. In Mercurio, add the host and set its **Post-login automation** to `herdr`.
   Each connection then attaches to the host's Herdr session, which keeps its
   panes and agents between connections.
3. For push alerts while the phone sleeps, set up the ntfy server, the ntfy app
   and the host watcher in [docs/PUSH.md](docs/PUSH.md).
4. To open several Herdr sessions at once on connect, list them in
   `~/.config/mercurio/consoles` on the host, for example:

   ```text
   # one console per line: <herdr session> [workspace label]
   work
   lab
   review checks
   ```

## Privacy

- **No Google services.** The build has no Google Play services, Firebase or
  analytics library. Push goes through UnifiedPush to a server you run.
- **Push messages carry ids only.** A push holds pane, tab and workspace ids
  and labels, never pane text, prompts or secrets. Mercurio reads the pane over
  SSH after it wakes.
- **Background logins for the Inbox.** With Include herdr-core agents on,
  the Inbox and Spaces log in, while they show, only to Herdr machines: a
  saved host that starts Herdr at login, or a machine where a console found
  Herdr or herdr-core. No other saved host gets a login. A machine that has no herdr-core is
  asked again only every few minutes, or when the Inbox opens, and a remembered
  machine that has none is dropped from the list. Turn the setting off and no
  login is made.
- **Questions store.** With a store address set in Settings, the Unblock view
  and the Inbox's Unblock key call that address only: they read its open
  questions and send the option you tap as the answer. Nothing else is sent, no
  other address is called, and with no address set no call is made.
- **Usage log.** Mercurio keeps a log of which controls you use, to guide
  design. It records action ids, never typed text, terminal output, hostnames,
  usernames, keys or passwords. It is stored in the app's private files.
  Recording is on by default. Turn off Record my usage in Settings, Usage and
  wish list, and nothing is recorded.
- **Voice key sends audio to your voice server.** With the voice key on, a
  take is recorded in the app's cache and sent over HTTP or HTTPS to the voice
  server set in the console's Settings panel (empty means the session's host),
  which returns the text. Plain http goes only to a tailnet, LAN or loopback
  address; any other host must use https. A take whose send fails stays in the
  cache until the next take replaces it, and a failure that can be retried (not
  bad audio, a take too large or a bad request) offers a retry.
  With the key off, no audio is recorded or sent.
- **Upload only over your own SSH.** The log and the wish list leave the phone
  only over an SSH session to a host named in that same settings section, and
  only when the session's host key matches the key pinned there. There is no
  HTTP endpoint for them and no third party.
- **Diagnostics on request.** A fix prompt is built on the phone with private
  keys and saved passwords removed. It goes to the clipboard only when you tap
  Copy fix prompt, and into the wish list only when you tap Send to wish list.

## License and credit

Mercurio is licensed under the [Apache License 2.0](LICENSE). See
[NOTICE](NOTICE) for what was changed and for third-party code.

Mercurio is built on the work of the ConnectBot project:

- [ConnectBot][connectbot] by Kenny Root and contributors, the app this is a
  fork of.
- [ConnectBot Terminal][termlib], the terminal emulator, by Kenny Root.
- [ConnectBot's fork of Trilead SSH-2][sshlib], the SSH library, originally by
  Christian Plattner.

The Herdr models and client in `solutions/ormus/logos/herd/` are adapted from
[Termish][termish] (MIT).

Mercurio is not affiliated with or endorsed by the ConnectBot project. Report
Mercurio problems in this repository, not upstream.

[connectbot]: https://github.com/connectbot/connectbot
[termlib]: https://github.com/connectbot/termlib
[sshlib]: https://github.com/connectbot/sshlib
[herdr]: https://github.com/herdrdev/herdr
[termish]: https://github.com/farlume/termish
[unifiedpush]: https://unifiedpush.org
[ntfy]: https://ntfy.sh
[ormus]: https://ormus.solutions
