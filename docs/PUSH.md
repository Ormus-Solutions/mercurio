# Push alerts: Herdr host to phone

Android freezes Mercurio when the phone sleeps, so its polling stops and a blocked agent waits
unseen. Push fixes that without Google: the host pushes, a self-hosted ntfy server relays, and the
ntfy app on the phone (the UnifiedPush distributor) wakes Mercurio.

```text
Herdr host                         ntfy server (Tailscale only)        phone
mercurio-push-watch  --POST JSON-->  /up<topic>  --held connection-->  ntfy app --UnifiedPush--> Mercurio
  follows the Herdr event socket      anonymous write on up* only        (one app kept awake)     reads the pane
  when a pane's agent turns blocked                                                               over SSH itself
```

The message carries ids and labels only. It never carries pane text, prompts or secrets; Mercurio
reads the pane over SSH after it wakes.

For a blocked pane the phone posts the "Needs you" at once, then reads the pane's last lines
over a short login with no terminal (`herdr pane read`) and puts them in the same notice, with
no second sound. It logs in only when nobody has to be asked: a key marked "load at startup"
(or the host's own key) with no passphrase, no confirmation and not in the Android keystore,
and a host key already saved for that host; a new or changed host key is refused and nothing
is saved. The read has 4 s, because the push service is unbound about 5 s after a push; past
that the result is dropped, the connection is closed and the notice keeps what the push carried
(a host that accepts the connection and never answers is given up on at the deadline too). The
usage log records `push:tail-read` or `push:tail-missed`, never the text; a host that cannot be
logged into without asking (no such key, a jump host, no saved host key) records neither. A push
that arrives with its 4 s already spent reads nothing and records `push:tail-missed`. A wake lock
is held from the push's arrival until the read ends (at most 5 s).

A push for the block a "Needs you" already shows changes nothing and reads nothing: the live
monitor posts that block too, often with its question. The push is the same block when its `ts`
is no more than 2 s after the time on the showing notice (`ts` is in whole seconds and the
host's clock may run a little ahead); a later `ts`, or none, is a new block.

A pane that blocks again while its "Needs you" still shows gets the same notice back, and it sounds,
as a new block does: the earlier notice may have been answered elsewhere and never cleared, and it must
not silence the agent's later questions. The earlier prompt's text goes at once, then the new prompt is read
(that read goes in quietly, as an update of the same block). A read still running for the
earlier block, or one that ends after the monitor posted a newer block, puts nothing in.

Approve and Deny answer only the prompt the notice showed. Each notice carries a mark of that prompt,
and the answer reads the host again and is refused (nothing sent) when the mark differs:

- Approve and Deny exist only when the pane shows a yes-or-no permission prompt (a highlighted "Yes"
  first and a plain "No" last). A plan pick, a question or a notice whose pane was not read shows and
  opens the app with no buttons.
- The prompt hash covers that prompt only: the question and command above the options (up to 4 lines,
  leaving out a running timer or token-count line) and the options through the last one. The footer
  and any status line under the prompt (a model, context or cost line) change while the prompt stays,
  so they are not hashed. The hash is taken from the whole pane read and carried on the notice, so
  wrapped options cannot push the prompt out of the shown tail.
- A notice raised by the live monitor carries the prompt hash and the agent's `state_change_seq`. The
  answer is refused when either differs. A Herdr build that reports no
  `state_change_seq` (or 0) gives no seq mark.
- A push has no `state_change_seq` (the watcher's message does not carry one; adding it in `host/`
  would be the fuller fix). A push-raised notice shows at once with no buttons; when the read of the
  pane's end lands (see above), the notice is posted again with Approve and Deny, held to the prompt
  hash. A push whose read missed, or whose pane shows no permission prompt, keeps no buttons and
  still opens the app.
- A notice leaves out what does not fit its room and says where. The start of a long command above the
  question keeps its first line, a mark ("..."), and its end; a long question keeps its start and its end
  with the same mark. A notice that cut what the dialog says gets no button of any kind (no option button, no Approve
  or Deny: Approve is the key of "1. Yes"), since a button could approve what the notice did not show. The
  dialog starts at the topmost solid rule that has a header under it ("Bash command", "Create file", a
  question's tab bar, the header line exactly); agent output above it may drop out without that effect, and so may the header line itself. A dialog paragraph left out whole leaves a mark. The notice also carries the cut (a field beside the prompt hash, also in a push's read), and Approve and Deny are refused when the screen read at the tap reads as cut.
- A herdr-core notice carries the agent's turn and the prompt hash; the answer is refused when either
  changed. With no prompt hash it offers no buttons.
- A herdr-core notice whose screen ends on a menu of a Claude agent (a permission or a question) gets one
  button per option instead, at most three ("1. Yes", "2. Yes, but only this file", "3. No, ..."), when
  they add a choice: a plain two-way yes or no keeps Approve and Deny. A free-text option ("Type
  something.", "Chat about this") gets no button, and neither does an option that grants more than this one
  action ("Yes, and don't ask again for ...", "Yes, allow all edits during this session", "Yes, always",
  "Yes, and use auto mode", "auto-accept edits", "bypass permissions", "for the rest of the session", "I trust
  this folder"; Ormus, 2026-11-26: "Remove them"), which stays in the notice's text and is picked in the
  terminal, and a number that an older notice presses for one is refused ("Open Mercurio to answer"). On a
  question, only an option that says yes is judged, so its ordinary answers keep their buttons; a multi-select, a set of questions or more than three
  picks gets none. A button presses the option's number (`hc keys <address> <n>`; inferred from the TUI
  path, where the number was measured) and is held to the agent's turn and to the hash of the notice's
  text: the answer reads the terminal again, makes the same text from its screen, and sends nothing when
  either differs or the number is no longer an option.
- A tap on a button replaces the notice at once, silently, with "Sending <button>..." and no buttons. A herdr-core
  terminal gets one answer per block (its turn and what its screen shows): the read, the check and the key run under
  one lock per terminal, and a second press of an answered block sends nothing and says "already got an answer".
  The memory ends when a press finds the terminal no longer blocked on it, and 20 s after the answer at the latest.
- A notice raised by a build before these marks existed carries none. Its answer sends nothing and says
  "Open Mercurio to answer."
- The Inbox chat's Approve and Deny are held to the `state_change_seq` the chat last read for that
  agent, and sent nothing ("Open Mercurio to answer.") when there is none. The Agents board shows
  Approve and Deny only for a yes-or-no prompt and holds the answer to the card's `state_change_seq`
  and that prompt's hash (an option pick, which names its own option, to the seq).

## Message

One JSON object per push, schema `v: 1`:

```json
{"v":1,"event":"pane.agent_status_changed","state":"blocked","host":"<hostname>","session":"default",
 "pane_id":"w1:p3","agent":"claude","workspace_id":"w1","workspace":"mercurio","tab_id":"w1:t2","tab":"build",
 "ts":1791214536}
```

`state` is Herdr's agent status (`blocked` by default, `done` too with `--states blocked,done`), or `cleared` from `--core`.
`workspace`, `tab` and `agent` can be null when Herdr has no label for them.

## herdr-core agents

The watcher follows herdr-core when started with `--core` (the unit in `host/` does: `ExecStart=%h/.local/bin/mercurio-push-watch --core --hc %h/.local/bin/hc`;
a user unit may not have `~/.local/bin` on its PATH, so `--hc` names it). Without `--core` it follows the old Herdr TUI only.
It runs `hc events --json` (a snapshot, then one line per change, a `heartbeat` every 15 s, and `missed` with a
fresh snapshot when it fell behind), and keeps the pipe alive: no line for 45 s kills the command and starts it
again with backoff (any error in the stream starts over; a bad endpoint is logged and skipped). After a reconnect or a `missed`, only changes since the last look push.

The rule is the desktop app's: a core agent that turns blocked (or error) always pushes; one that finishes pushes
only if nobody looked (the shared label `herdr.seen` is not at its turn), judged after a 3 s grace (`--seen-grace`)
so the desktop app can mark it first (and it waits for its own `turn` event, so it is judged on its own turn); a terminal with a parent (a helper) never pushes, and neither does a remote machine's terminal (`box/t7`): that machine's own watcher announces it. A repeat of the same block inside `--debounce` is dropped; a new block is not (the key is each block of a terminal, not each turn: an agent may ask twice in one turn). `--states` does not apply to core: blocks and finishes both push. A block waits for the
`turn` event that follows its status (at most 1 s), because the phone guards Approve on the turn.

A core push that fails (the ntfy server unreachable, a timeout, a 5xx or 429 answer) is sent again, to the
endpoints that failed only, after 5 s, then 15 s, then 45 s, and then given up. A retry goes out only while the
terminal still waits in that state in that turn (a block answered meanwhile, or a newer turn, sends nothing),
and only to endpoints still in the file. At most 20 retries wait at once; the rest are dropped with a log line.
A refusal (a 4xx other than 429), a bad URL and any error that is not a network failure are not sent again. The log names the kind of failure (`OSError`, `HTTP 503`), never its message: that can carry the endpoint URL. Limits, by design: a POST that the server accepted but whose answer timed out is sent again, and the phone drops the repeat (the same notice tag); the tries cover about 65 s, and a longer outage loses the push. The TUI watcher (no `--core`) still tries once.
A failed `cleared` is sent again too; it holds until the terminal blocks again (a newer block), and is still sent when the terminal is gone.

```json
{"v":1,"event":"pane.agent_status_changed","state":"blocked","host":"<hostname>","session":"@core",
 "pane_id":"t15","agent":"claude-code","kind":"permission","turn":4,"workspace_id":null,
 "workspace":"<space>","tab_id":null,"tab":"<tab>","ts":1791214536,"ts_ms":1791214536123}
```

`session` is `@core` and `pane_id` is the terminal address (`t15`). `kind` is why it blocks
(`permission`, `question`, `auth`, anything else is dropped; null for a finish); `agent` is the status `app`, at most 64 characters. Space and tab come from the terminal's `where` label.
The screen, title and status message never leave the host.

A block this watcher pushed is cleared when the terminal leaves it: the watcher pushes `"state":"cleared"` (same fields as a
block, `kind` null, the terminal's `turn`) at once when the status changes to anything but blocked or error, whether the
question was answered on the desktop app or in a terminal, and whatever the agent does next (a finish follows as its own
alert when nobody looked; one somebody looked at pushes nothing, and would leave the notice without the clearing). A block
the watcher never pushed (one there at start, or answered before its push went out) has nothing to clear. A terminal that is closed (or missing from a fresh snapshot) while its announced block shows is cleared too. What the watcher announced is kept in memory: after a restart it forgets, and a Needs you shown before it stays until the agent finishes or the app's own monitor takes it down. A terminal's blocks go out at least 5 s apart (`BLOCK_FLOOR`): a flapping terminal cannot push without limit, and a second block inside the floor is held and goes when the floor ends if the terminal still needs you. The schema stays
`v: 1`: a new `state` is an addition. A phone that does not know `cleared` reads its state as unknown and posts nothing.

On the phone a `@core` push becomes the same "Needs you" or "Finished" notice the app's own core monitor
posts (same tag, so they replace each other), with Approve and Deny only for a permission block of a proven kind.
The question is read the same way, inside the same 4 s: a short login with no terminal, `hc get <address> --json`
through the login shell, the end of its `screen`. When that login is not possible the notice keeps what the push
carried.

A `cleared` push takes that terminal's "Needs you" down, unless the notice showing is of a later block (its time is after the clearing's `ts_ms`; without `ts_ms`, after the
end of the clearing's `ts` second); no sound, and a question read still running puts nothing back. The phone remembers the newest clearing of each terminal (in memory only: a restart forgets it) and ignores a `blocked` push no newer than it (a retry that arrives after the answer). A core push carries `ts_ms` (the time in milliseconds) beside `ts`, which orders a clearing and the next block of one second; a block's `ts_ms` is always above the clearing's before it. With `ts_ms` on both, it decides (equal or lower is late); otherwise whole seconds decide and only a strictly older block is late, so a block of the same second as a clearing is never lost. The usage log records `push:cleared`.

## Endpoints file

`${XDG_CONFIG_HOME:-~/.config}/mercurio/push-endpoints` on each Herdr host. One push endpoint URL
per line; blank lines and `#` comments are ignored; only `http` and `https` URLs count. Mercurio
writes its UnifiedPush endpoint here over SSH when it connects and Herdr answers on the host: the TUI's
session snapshot, or a herdr-core read (a host with only herdr-core gets it from the second; the herdr-core
setting must be on). It waits for that answer as long as the connection lives, so a core read that comes late, or a setting turned on later, still writes it. The watcher reads the file again
on every push, so a new or replaced URL takes effect without a restart. No file means no pushes.

An endpoint URL is a write capability for one phone. Keep the file mode 600.

## ntfy server (one per tailnet)

Use the official static binary as a systemd user service. No root.

```sh
# binary (check the release checksum first)
curl -fsSLO https://github.com/binwiederhier/ntfy/releases/download/v2.28.0/ntfy_2.28.0_linux_amd64.tar.gz
curl -fsSLO https://github.com/binwiederhier/ntfy/releases/download/v2.28.0/checksums.txt
grep linux_amd64.tar.gz checksums.txt | sha256sum -c -
tar xzf ntfy_2.28.0_linux_amd64.tar.gz
install -m 755 ntfy_2.28.0_linux_amd64/ntfy ~/.local/bin/ntfy

# phone user password, and its bcrypt hash for the config
mkdir -p ~/.config/ntfy ~/.local/state/ntfy && chmod 700 ~/.config/ntfy ~/.local/state/ntfy
(umask 077; python3 -c "import secrets; print(secrets.token_urlsafe(18))" > ~/.config/ntfy/phone-password)
ntfy user hash    # paste the password twice; copy the $2a$... line
```

`~/.config/ntfy/server.yml` (mode 600):

```yaml
base-url: "http://<tailscale-ip>:2586"
listen-http: "<tailscale-ip>:2586"     # Tailscale address only, never 0.0.0.0
cache-duration: "1h"                   # in memory only; lets the phone catch up after a drop
auth-file: "<home>/.local/state/ntfy/user.db"
auth-default-access: "deny-all"
auth-users:
  - '<phone-user>:<bcrypt-hash>:user'
auth-access:
  - "*:up*:write-only"                 # hosts publish anonymously, UnifiedPush topics only
  - "<phone-user>:up*:read-only"       # the phone reads them
web-root: "disable"
```

No `attachment-cache-dir` (attachments off) and no `upstream-base-url` (nothing goes to ntfy.sh or
Firebase).

`~/.config/systemd/user/ntfy.service`:

```ini
[Unit]
Description=ntfy push server (UnifiedPush relay for Mercurio, Tailscale only)

[Service]
ExecStart=%h/.local/bin/ntfy serve --config %h/.config/ntfy/server.yml
Restart=always
RestartSec=10

[Install]
WantedBy=default.target
```

```sh
systemctl --user daemon-reload && systemctl --user enable --now ntfy.service
loginctl show-user "$USER" -p Linger    # Linger=yes keeps user services up with nobody logged in
```

Check the access rules (expected codes in comments):

```sh
B=http://<tailscale-ip>:2586
curl -s -o /dev/null -w '%{http_code}\n' -d hi $B/upCheck1              # 200 anonymous write, up*
curl -s -o /dev/null -w '%{http_code}\n' -d hi $B/other                 # 403 anything else
curl -s -o /dev/null -w '%{http_code}\n' "$B/upCheck1/json?poll=1"      # 403 anonymous read
curl -s -u <phone-user>:"$(cat ~/.config/ntfy/phone-password)" "$B/upCheck1/json?poll=1&since=all"  # the message
```

## Phone

1. Install the ntfy app. The F-Droid build has no Google libraries.
2. Settings, Manage users, Add user: server `http://<tailscale-ip>:2586`, the phone user, and the
   password from `~/.config/ntfy/phone-password` on the server host.
3. Settings, Default server: `http://<tailscale-ip>:2586`. UnifiedPush registrations go to the
   default server, so set it before Mercurio registers.
4. Let ntfy ignore battery optimization when it asks. It is the one app that stays awake.
5. Tailscale must be on for the phone to reach the server.

## Watcher on a Herdr host

Needs `python3` and a route to the ntfy server (Tailscale). Nothing else.

```sh
install -m 755 host/mercurio-push-watch ~/.local/bin/mercurio-push-watch
install -m 644 host/mercurio-push-watch.service ~/.config/systemd/user/
systemctl --user daemon-reload && systemctl --user enable mercurio-push-watch.service
systemctl --user restart mercurio-push-watch.service
journalctl --user -u mercurio-push-watch -f    # "following herdr-core (hc events)"
mercurio-push-watch --check                    # ok: N terminals, M endpoints ...  (exit 0)
```

The unit expects `hc` at `~/.local/bin/hc`. A drop-in from an earlier install
(`~/.config/systemd/user/mercurio-push-watch.service.d/`) that sets its own `ExecStart=` wins over the unit
file: remove it, or `systemctl --user cat mercurio-push-watch` shows which line runs.

### Health

With `--core` the watcher writes `${XDG_STATE_HOME:-~/.local/state}/mercurio/push-watch.json` (mode 600): its own
sha256 (which copy runs), its mode, the last snapshot time, the last time hc wrote a line it could parse, the number of
terminals it knows, the number of endpoints and of bad lines in the endpoints file (`endpoint_errors`: a line that is not a URL is skipped, the good ones still get the push), the last error's type and the last push's result (ok or not, and the
error's type; never a URL). It writes on every heartbeat (every 15 s) and on every failed start of hc.

`mercurio-push-watch --check` reads that file, prints one line and exits 0 when the watcher hears hc and has an
endpoint. It exits 2 when it is deaf (no parsed line from hc for 60 s, or no snapshot yet: a wrong `--hc` path, a
renamed field, a dead core) or the state is older than 120 s (not running), and 3 when no endpoint is
written (the phone has not synced to this host yet).

The unit has `WatchdogSec=120` and `NotifyAccess=main`. The process pings systemd every 30 s while the core thread
makes progress: it read a line from hc, started or ended a try of hc (a failing hc is retried with a backoff of 60 s at
most), or sent a push; within 90 s. A core thread that is stuck (a call that never returns) stops the pings, systemd ends
the process after 120 s and `Restart=on-failure` starts it again. A core watcher that is only deaf (a wrong `--hc` path,
herdr-core down) still makes progress, so it is not restarted: that would lose the blocks the watcher knows (a restart
starts silent about blocks already there) and the new process would be as deaf. It shows in `mercurio-push-watch --check`
and the state file, and a silent hc is cut after 45 s by the watcher itself. If the core thread dies, the whole process
exits 1 and systemd starts it again.

It follows every running Herdr session (the default one and each under `~/.config/herdr/sessions/`)
and looks for new ones every 15 s; each alert names its session, and Mercurio answers Approve and
Deny in that session. To follow one session only, add `--session <name>` to `ExecStart`.
It resubscribes when panes open or close, reconnects with backoff (up to 60 s) when the Herdr
server restarts, and pushes one alert per pane per 20 s at most (`--debounce`). It stays quiet
about panes that were already blocked when it started. With no Herdr config directory on the host
it exits 0 and systemd leaves it stopped.

Manual test without the app, using a throwaway topic:

```sh
T=upTest$RANDOM
curl -sN -u <phone-user>:<password> http://<tailscale-ip>:2586/$T/json &      # subscriber
mkdir -p ~/.config/mercurio && echo "http://<tailscale-ip>:2586/$T?up=1" >> ~/.config/mercurio/push-endpoints
# make an agent blocked in a pane of your own; the subscriber prints the message
```

Remove the test line from the endpoints file afterwards.

## Stop or remove

```sh
systemctl --user disable --now mercurio-push-watch.service   # on each Herdr host
systemctl --user disable --now ntfy.service                  # on the server host
```

Removing the unit files and binaries after that leaves nothing running.

## Troubleshooting

- No push when an agent asks for permission: check `herdr pane get <pane>` shows `agent` and
  `agent_status: blocked`. Herdr names the agent from the process. A wrapper that `exec`s Claude
  Code's versioned binary (`~/.local/share/claude/versions/2.x.y`) runs as `2.x.y`, so Herdr never
  identifies it and never reports blocked. Exec it through a path whose last part is `claude`.
- `mercurio-push-watch --check` says `deaf`: `hc` is not at the path the unit gives, or herdr-core is down; the state file's
  `last_error` says which.
- `no endpoints in ...` in the journal: the app has not written its endpoint to this host yet.
- `push to <host> failed`: the ntfy server is down or not reachable over Tailscale. A core push is tried again (see
  above); `gave up after 4 tries` means the server stayed away for about a minute.

Tests: `python3 -m unittest discover -s host/tests` (fake Herdr socket, no network).
