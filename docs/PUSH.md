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

A pane that blocks again while its "Needs you" still shows gets the same notice back, quietly:
the earlier prompt's text goes at once, then the new prompt is read. A read still running for the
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
- A herdr-core notice carries the agent's turn and the prompt hash; the answer is refused when either
  changed. With no prompt hash it offers no buttons.
- A herdr-core notice whose screen ends on a menu of a Claude agent (a permission or a question) gets one
  button per option instead, at most three ("1. Yes", "2. Yes, and always allow ...", "3. No, ..."), when
  they add a choice: a plain two-way yes or no keeps Approve and Deny. A free-text option ("Type
  something.", "Chat about this") gets no button; a multi-select, a set of questions or more than three
  picks gets none. A button presses the option's number (`hc keys <address> <n>`; inferred from the TUI
  path, where the number was measured) and is held to the agent's turn and to the hash of the notice's
  text: the answer reads the terminal again, makes the same text from its screen, and sends nothing when
  either differs or the number is no longer an option.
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

`state` is Herdr's agent status (`blocked` by default, `done` too with `--states blocked,done`).
`workspace`, `tab` and `agent` can be null when Herdr has no label for them.

## herdr-core agents

The watcher can follow herdr-core too. It is off unless started with `--core` (for the systemd unit:
`systemctl --user edit mercurio-push-watch`, set `ExecStart=` empty, then `ExecStart=%h/.local/bin/mercurio-push-watch --core --hc %h/.local/bin/hc`; a user unit may not have `~/.local/bin` on its PATH).
It runs `hc events --json` (a snapshot, then one line per change, a `heartbeat` every 15 s, and `missed` with a
fresh snapshot when it fell behind), and keeps the pipe alive: no line for 45 s kills the command and starts it
again with backoff (any error in the stream starts over; a bad endpoint is logged and skipped). After a reconnect or a `missed`, only changes since the last look push.

The rule is the desktop app's: a core agent that turns blocked (or error) always pushes; one that finishes pushes
only if nobody looked (the shared label `herdr.seen` is not at its turn), judged after a 3 s grace (`--seen-grace`)
so the desktop app can mark it first (and it waits for its own `turn` event, so it is judged on its own turn); a terminal with a parent (a helper) never pushes, and neither does a remote machine's terminal (`box/t7`): that machine's own watcher announces it. A repeat of the same alert for the same turn inside `--debounce` is dropped; a new turn is not. `--states` does not apply to core: blocks and finishes both push. A block waits for the
`turn` event that follows its status (at most 1 s), because the phone guards Approve on the turn.

```json
{"v":1,"event":"pane.agent_status_changed","state":"blocked","host":"<hostname>","session":"@core",
 "pane_id":"t15","agent":"claude-code","kind":"permission","turn":4,"workspace_id":null,
 "workspace":"<space>","tab_id":null,"tab":"<tab>","ts":1791214536}
```

`session` is `@core` and `pane_id` is the terminal address (`t15`). `kind` is why it blocks
(`permission`, `question`, `auth`, anything else is dropped; null for a finish); `agent` is the status `app`, at most 64 characters. Space and tab come from the terminal's `where` label.
The screen, title and status message never leave the host.

On the phone a `@core` push becomes the same "Needs you" or "Finished" notice the app's own core monitor
posts (same tag, so they replace each other), with Approve and Deny only for a permission block of a proven kind.
The question is read the same way, inside the same 4 s: a short login with no terminal, `hc get <address> --json`
through the login shell, the end of its `screen`. When that login is not possible the notice keeps what the push
carried.

## Endpoints file

`${XDG_CONFIG_HOME:-~/.config}/mercurio/push-endpoints` on each Herdr host. One push endpoint URL
per line; blank lines and `#` comments are ignored; only `http` and `https` URLs count. Mercurio
writes its UnifiedPush endpoint here over SSH when it connects. The watcher reads the file again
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
systemctl --user daemon-reload && systemctl --user enable --now mercurio-push-watch.service
journalctl --user -u mercurio-push-watch -f    # "watching N panes on .../herdr.sock"
```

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
- `no endpoints in ...` in the journal: the app has not written its endpoint to this host yet.
- `push to <host> failed`: the ntfy server is down or not reachable over Tailscale.

Tests: `python3 -m unittest discover -s host/tests` (fake Herdr socket, no network).
