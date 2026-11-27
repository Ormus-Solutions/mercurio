"""Tests for host/mercurio-push-watch against a fake Herdr API socket.

Run: python3 -m unittest discover -s host/tests
"""

from __future__ import annotations

import importlib.machinery
import hashlib
import importlib.util
import json
import os
import queue
import socket
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).resolve().parent.parent / "mercurio-push-watch"


def load_watch():
    loader = importlib.machinery.SourceFileLoader("mercurio_push_watch", str(SCRIPT))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


pw = load_watch()


def pane(pane_id, status, agent="claude", tab="w1:t1"):
    return {
        "pane_id": pane_id,
        "agent_status": status,
        "agent": agent,
        "workspace_id": "w1",
        "tab_id": tab,
        "terminal_title": "SECRET PANE TEXT",
    }


class FakeHerdr:
    """Answers session.snapshot and events.subscribe like Herdr's API socket."""

    def __init__(self, path):
        self.path = path
        self.panes = []
        self.subscribes = []
        self.streams = []
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.server.bind(path)
        self.server.listen()
        threading.Thread(target=self.serve, daemon=True).start()

    def snapshot(self):
        return {
            "panes": list(self.panes),
            "workspaces": [{"workspace_id": "w1", "label": "mercurio"}],
            "tabs": [{"tab_id": "w1:t1", "label": "build"}],
        }

    def serve(self):
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            threading.Thread(target=self.handle, args=(conn,), daemon=True).start()

    def handle(self, conn):
        with conn:
            req = json.loads(conn.makefile().readline())
            if req["method"] == "session.snapshot":
                reply = {"id": req["id"], "result": {"type": "session_snapshot", "snapshot": self.snapshot()}}
                conn.sendall((json.dumps(reply) + "\n").encode())
                return
            events = queue.Queue()
            self.streams.append(events)
            self.subscribes.append(req["params"]["subscriptions"])
            conn.sendall((json.dumps({"id": req["id"], "result": {"type": "subscription_started"}}) + "\n").encode())
            while True:
                event = events.get()
                if event is None:
                    return  # drop the stream, as a Herdr restart does
                conn.sendall((json.dumps(event) + "\n").encode())

    def send(self, event):
        """Deliver to the newest subscription, the one the watcher is reading."""
        self.streams[-1].put(event)

    def status(self, pane_id, status):
        self.send(
            {
                "event": "pane.agent_status_changed",
                "data": {"pane_id": pane_id, "agent_status": status, "agent": "claude", "workspace_id": "w1"},
            }
        )

    def close(self):
        self.server.close()


def wait_for(check, timeout=5.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if check():
            return True
        time.sleep(0.02)
    return False


class WatchTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.sock = os.path.join(self.tmp.name, "herdr.sock")
        self.endpoints = os.path.join(self.tmp.name, "push-endpoints")
        Path(self.endpoints).write_text("# phone\nhttps://push.example/upAbc?up=1\n\nnot-a-url\n")
        self.herdr = FakeHerdr(self.sock)
        self.posts = []
        self.clock = [100.0]

    def tearDown(self):
        if self.herdr.streams:
            self.herdr.send(None)
        self.herdr.close()
        self.tmp.cleanup()

    def start(self, states=("blocked",)):
        watcher = pw.Watcher(
            self.sock,
            "default",
            "sun",
            states,
            20.0,
            self.endpoints,
            post=lambda url, body: self.posts.append((url, json.loads(body))) or 200,
            clock=lambda: self.clock[0],
        )
        threading.Thread(target=watcher.run, daemon=True).start()
        self.assertTrue(wait_for(lambda: self.herdr.subscribes))
        return watcher

    def test_blocked_pushes_labels_and_no_pane_text(self):
        self.herdr.panes = [pane("w1:p1", "working")]
        self.start()
        self.herdr.status("w1:p1", "blocked")
        self.assertTrue(wait_for(lambda: self.posts))
        url, body = self.posts[0]
        self.assertEqual(url, "https://push.example/upAbc?up=1")
        self.assertEqual(body["event"], "pane.agent_status_changed")
        self.assertEqual(
            (body["state"], body["host"], body["session"], body["pane_id"], body["agent"]),
            ("blocked", "sun", "default", "w1:p1", "claude"),
        )
        self.assertEqual((body["workspace"], body["tab"]), ("mercurio", "build"))
        self.assertNotIn("SECRET", json.dumps(body))

    def test_already_blocked_at_start_is_silent(self):
        self.herdr.panes = [pane("w1:p1", "blocked")]
        self.start()
        self.herdr.status("w1:p1", "blocked")
        time.sleep(0.2)
        self.assertEqual(self.posts, [])

    def test_repeat_within_debounce_pushes_once(self):
        self.herdr.panes = [pane("w1:p1", "working")]
        self.start()
        for status in ("blocked", "working", "blocked"):
            self.herdr.status("w1:p1", status)
        time.sleep(0.2)
        self.assertEqual(len(self.posts), 1)
        self.clock[0] += 21
        self.herdr.status("w1:p1", "working")
        self.herdr.status("w1:p1", "blocked")
        self.assertTrue(wait_for(lambda: len(self.posts) == 2))

    def test_only_chosen_states_push(self):
        self.herdr.panes = [pane("w1:p1", "working")]
        self.start(states=("blocked", "done"))
        for status in ("idle", "working", "done"):
            self.herdr.status("w1:p1", status)
        self.assertTrue(wait_for(lambda: self.posts))
        time.sleep(0.2)
        self.assertEqual([b["state"] for _, b in self.posts], ["done"])

    def test_new_pane_resubscribes_and_is_watched(self):
        self.herdr.panes = [pane("w1:p1", "idle")]
        self.start()
        self.herdr.panes.append(pane("w1:p2", "idle"))
        self.herdr.send({"event": "pane_created", "data": {"pane": pane("w1:p2", "idle")}})
        self.assertTrue(wait_for(lambda: len(self.herdr.subscribes) == 2))
        watched = [s.get("pane_id") for s in self.herdr.subscribes[1] if s["type"] == "pane.agent_status_changed"]
        self.assertEqual(watched, ["w1:p1", "w1:p2"])
        self.herdr.status("w1:p2", "blocked")
        self.assertTrue(wait_for(lambda: self.posts))

    def test_reconnects_after_stream_drops(self):
        self.herdr.panes = [pane("w1:p1", "idle")]
        self.start()
        self.herdr.send(None)
        self.assertTrue(wait_for(lambda: len(self.herdr.subscribes) == 2))
        self.herdr.status("w1:p1", "blocked")
        self.assertTrue(wait_for(lambda: self.posts))


class SessionsTest(unittest.TestCase):
    """Every running Herdr session is followed, each push names its session."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.env = mock.patch.dict(os.environ, {"XDG_CONFIG_HOME": self.tmp.name})
        self.env.start()
        os.environ.pop("HERDR_SOCKET_PATH", None)
        self.herdr = os.path.join(self.tmp.name, "herdr")
        os.makedirs(os.path.join(self.herdr, "sessions"))
        self.endpoints = os.path.join(self.tmp.name, "push-endpoints")
        Path(self.endpoints).write_text("https://push.example/upAbc\n")
        self.servers = {}
        self.posts = []

    def tearDown(self):
        for server in self.servers.values():
            if server.streams:
                server.send(None)
            server.close()
        self.env.stop()
        self.tmp.cleanup()

    def serve(self, name):
        path = pw.herdr_socket(name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        server = FakeHerdr(path)
        server.panes = [pane("w1:p1", "working")]
        self.servers[name] = server
        return server

    def make(self, sock_path, session):
        post = lambda url, body: self.posts.append(json.loads(body)) or 200  # noqa: E731
        return pw.Watcher(sock_path, session, "sun", ["blocked"], 20.0, self.endpoints, post=post)

    def test_finds_running_sessions_and_skips_a_stale_socket(self):
        self.serve("default")
        self.serve("work")
        stale = pw.herdr_socket("old")
        os.makedirs(os.path.dirname(stale))
        Path(stale).touch()
        self.assertEqual(sorted(pw.herdr_sessions()), ["default", "old", "work"])
        self.assertFalse(pw.running(stale))
        sessions = pw.Sessions(self.make)
        sessions.scan()
        self.assertEqual(sorted(sessions.threads), ["default", "work"])

    def test_each_session_pushes_under_its_own_name(self):
        default, work = self.serve("default"), self.serve("work")
        pw.Sessions(self.make).scan()
        self.assertTrue(wait_for(lambda: default.subscribes and work.subscribes))
        work.status("w1:p1", "blocked")
        self.assertTrue(wait_for(lambda: self.posts))
        default.status("w1:p1", "blocked")
        self.assertTrue(wait_for(lambda: len(self.posts) == 2))
        # The same pane id in two sessions: two pushes, told apart by the session.
        self.assertEqual([(b["session"], b["pane_id"]) for b in self.posts], [("work", "w1:p1"), ("default", "w1:p1")])

    def test_a_rescan_adds_a_new_session_once(self):
        self.serve("default")
        sessions = pw.Sessions(self.make)
        sessions.scan()
        first = sessions.threads["default"]
        late = self.serve("late")
        sessions.scan()
        self.assertIs(sessions.threads["default"], first)
        self.assertIn("late", sessions.threads)
        self.assertTrue(wait_for(lambda: late.subscribes))


class NoHerdrTest(unittest.TestCase):
    def test_exits_cleanly_without_herdr(self):
        with tempfile.TemporaryDirectory() as tmp:
            watcher = pw.Watcher(
                os.path.join(tmp, "missing", "herdr.sock"), "default", "sun", ["blocked"], 20.0, os.path.join(tmp, "e")
            )
            self.assertEqual(watcher.run(), 0)

    def test_sessions_exit_cleanly_without_herdr(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, {"XDG_CONFIG_HOME": tmp}):
            self.assertEqual(pw.Sessions(lambda sock, name: None).run(), 0)

    def test_endpoints_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "e")
            self.assertEqual(pw.read_endpoints(path), [])
            Path(path).write_text("# c\n http://a/upX \nftp://b\n\n")
            self.assertEqual(pw.read_endpoints(path), ["http://a/upX"])


# --- herdr-core -------------------------------------------------------------
# Lines are what `hc events --json` prints (measured on an isolated core): first the
# snapshot object, then one JSON-RPC notification per line.


def term(address="t1", state=None, kind=None, turn=0, parent=None, labels=None, app="claude-code", msg="SECRET MSG"):
    status = None if state is None else {"app": app, "state": state, "msg": msg}
    if status and kind:
        status["kind"] = kind
    return {
        "address": address,
        "argv": ["SECRET-ARGV"],
        "labels": {"where": "alpha · ONE / build", **(labels or {})},
        "parent": parent,
        "status": status,
        "title": "SECRET TITLE",
        "screen": "exact",
        "turn": turn,
        "state": "live",
    }


def snap(*terminals, seq=0):
    return json.dumps({"channel": None, "seq": seq, "terminals": list(terminals)})


def ev(seq, kind, address, data):
    return json.dumps(
        {"jsonrpc": "2.0", "method": "event", "params": {"seq": seq, "type": kind, "terminal": address, "data": data}}
    )


def status_ev(seq, address, state, kind=None, app="claude-code"):
    status = {"app": app, "state": state, "msg": "SECRET MSG"}
    if kind:
        status["kind"] = kind
    return ev(seq, "status", address, {"records": {}, "reported": True, "status": status})


def turn_ev(seq, address, turn, state):
    return ev(seq, "turn", address, {"turn": turn, "state": state})


def missed(seq, *terminals):
    return json.dumps({"jsonrpc": "2.0", "method": "missed", "params": {"seq": seq, "terminals": list(terminals)}})


HEARTBEAT = json.dumps({"jsonrpc": "2.0", "method": "heartbeat", "params": {"seq": 1}})


class Timers:
    """A scheduler the test drives by hand: nothing fires until [advance]."""

    def __init__(self):
        self.now = 0.0
        self.waiting = []

    def schedule(self, delay, fn):
        self.waiting.append((self.now + delay, fn))

    def advance(self, seconds):
        self.now += seconds
        due = sorted((w for w in self.waiting if w[0] <= self.now), key=lambda w: w[0])
        self.waiting = [w for w in self.waiting if w[0] > self.now]
        for _, fn in due:
            fn()


class CoreWatchTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.endpoints = os.path.join(self.tmp.name, "push-endpoints")
        Path(self.endpoints).write_text("https://push.example/upAbc\n")
        self.posts = []
        self.timers = Timers()
        self.rounds = []

    def tearDown(self):
        self.tmp.cleanup()

    def watcher(self, **kw):
        def spawn():
            if not self.rounds:
                raise KeyboardInterrupt
            return iter(self.rounds.pop(0))

        return pw.CoreWatcher(
            "box",
            self.endpoints,
            kw.pop("debounce", 20.0),
            post=lambda url, body: self.posts.append(json.loads(body)) or 200,
            clock=lambda: self.timers.now,
            spawn=spawn,
            schedule=self.timers.schedule,
            sleep=lambda s: None,
            **kw,
        )

    def feed(self, *lines, w=None):
        w = w or self.watcher()
        self.last = w
        w.consume(iter(lines))
        return w

    # The rule, as the desktop app has it (herdr-app model.rs `alert`).
    def test_alert_rule(self):
        rule = pw.core_alert
        self.assertEqual(rule("working", "blocked"), "blocked")
        self.assertEqual(rule(None, "blocked"), "blocked")
        self.assertEqual(rule("working", "error"), "blocked")
        self.assertIsNone(rule("blocked", "blocked"))
        self.assertIsNone(rule("blocked", "error"))
        self.assertEqual(rule("working", "done"), "done")
        self.assertEqual(rule("working", "idle"), "done")
        self.assertEqual(rule("blocked", "idle"), "done")
        self.assertIsNone(rule("done", "idle"))
        self.assertIsNone(rule("idle", "done"))
        self.assertIsNone(rule(None, "idle"))
        self.assertIsNone(rule("working", None))
        self.assertIsNone(rule("working", "working"))

    def test_blocked_pushes_once_the_turn_is_known_and_carries_ids_only(self):
        self.feed(snap(term(state="working")), status_ev(1, "t1", "blocked", kind="permission"))
        self.assertEqual(self.posts, [])  # waits for the turn event, which comes after the status
        self.feed(turn_ev(2, "t1", 1, "blocked"), w=self.last)
        self.assertEqual(len(self.posts), 1)
        body = self.posts[0]
        self.assertEqual(
            (body["v"], body["event"], body["state"], body["host"], body["session"], body["pane_id"]),
            (1, "pane.agent_status_changed", "blocked", "box", "@core", "t1"),
        )
        self.assertEqual((body["agent"], body["kind"], body["turn"]), ("claude-code", "permission", 1))
        self.assertEqual((body["workspace"], body["tab"]), ("alpha · ONE", "build"))
        self.assertNotIn("SECRET", json.dumps(body))
        self.assertEqual(
            set(body),
            {
                "v",
                "event",
                "state",
                "host",
                "session",
                "pane_id",
                "agent",
                "kind",
                "turn",
                "workspace",
                "tab",
                "workspace_id",
                "tab_id",
                "ts",
                "ts_ms",
            },
        )

    def test_blocked_without_a_turn_event_pushes_when_the_settle_time_runs_out(self):
        w = self.watcher()
        self.last = w
        w.consume(iter([snap(term(state="working")), status_ev(1, "t1", "blocked", kind="question")]))
        self.timers.advance(0.5)
        self.assertEqual(self.posts, [])
        self.timers.advance(1.0)
        self.assertEqual([(p["state"], p["turn"]) for p in self.posts], [("blocked", 0)])

    def test_a_block_already_there_at_start_is_silent(self):
        self.feed(snap(term(state="blocked", kind="permission", turn=3)), HEARTBEAT, turn_ev(1, "t1", 3, "blocked"))
        self.timers.advance(10)
        self.assertEqual(self.posts, [])

    def test_a_block_answered_before_the_push_goes_out_is_dropped(self):
        w = self.watcher()
        w.consume(iter([snap(term(state="working")), status_ev(1, "t1", "blocked"), status_ev(2, "t1", "working")]))
        self.timers.advance(5)
        self.assertEqual(self.posts, [])

    def test_a_helper_never_pushes(self):
        helper = term("t2", state="working", parent="t1")
        self.feed(
            snap(term("t1", state="idle"), helper),
            status_ev(1, "t2", "blocked", kind="permission"),
            turn_ev(2, "t2", 1, "blocked"),
            status_ev(3, "t2", "working"),
            status_ev(4, "t2", "done"),
            turn_ev(5, "t2", 2, "done"),
        )
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_a_helper_created_later_never_pushes(self):
        self.feed(
            snap(),
            ev(1, "created", "t2", term("t2", parent="t1")),
            status_ev(2, "t2", "blocked"),
            turn_ev(3, "t2", 1, "blocked"),
        )
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_done_nobody_looked_pushes_after_the_seen_grace(self):
        self.feed(snap(term(state="working")), status_ev(1, "t1", "done"), turn_ev(2, "t1", 4, "done"))
        self.timers.advance(1)
        self.assertEqual(self.posts, [])  # the desktop app may still mark it seen
        self.timers.advance(5)
        self.assertEqual([(p["state"], p["turn"], p["kind"]) for p in self.posts], [("done", 4, None)])
        self.assertNotIn("SECRET", json.dumps(self.posts[0]))

    def test_done_that_was_seen_does_not_push(self):
        self.feed(
            snap(term(state="working", turn=3, labels={"herdr.seen": "3"})),
            status_ev(1, "t1", "done"),
            turn_ev(2, "t1", 4, "done"),
            ev(3, "labels", "t1", {"labels": {"where": "alpha · ONE / build", "herdr.seen": "4"}}),
        )
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_a_seen_mark_of_an_older_turn_does_not_hide_a_done(self):
        self.feed(
            snap(term(state="working", turn=3, labels={"herdr.seen": "3"})),
            status_ev(1, "t1", "done"),
            turn_ev(2, "t1", 4, "done"),
        )
        self.timers.advance(30)
        self.assertEqual(len(self.posts), 1)

    def test_done_then_working_again_before_the_grace_is_dropped(self):
        self.feed(
            snap(term(state="working")),
            status_ev(1, "t1", "done"),
            turn_ev(2, "t1", 1, "done"),
            status_ev(3, "t1", "working"),
        )
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_done_then_idle_is_one_push_at_most(self):
        self.feed(
            snap(term(state="working")),
            status_ev(1, "t1", "done"),
            turn_ev(2, "t1", 1, "done"),
            status_ev(3, "t1", "idle"),
        )
        self.timers.advance(30)
        self.assertEqual(len(self.posts), 1)

    def test_error_counts_as_blocked(self):
        self.feed(snap(term(state="working")), status_ev(1, "t1", "error"), turn_ev(2, "t1", 1, "error"))
        self.assertEqual([p["state"] for p in self.posts], ["blocked"])

    def test_a_terminal_that_never_reported_a_status_never_pushes(self):
        self.feed(snap(term(state=None)), ev(1, "title", "t1", {"title": "x"}), ev(2, "foreground", "t1", {}))
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_a_remote_machines_terminal_never_pushes(self):
        # Its own host's watcher says it; two watchers would ring twice for one block.
        self.feed(
            snap(term("rohan/t7", state="working")),
            status_ev(1, "rohan/t7", "blocked"),
            turn_ev(2, "rohan/t7", 1, "blocked"),
        )
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_a_second_block_in_a_new_turn_pushes_even_inside_the_debounce(self):
        self.feed(
            snap(term(state="working")),
            status_ev(1, "t1", "blocked"),
            turn_ev(2, "t1", 1, "blocked"),
            status_ev(3, "t1", "working"),
            status_ev(4, "t1", "blocked"),
            turn_ev(5, "t1", 2, "blocked"),
        )
        self.timers.advance(pw.BLOCK_FLOOR + 1)  # the second block waits out the floor
        self.assertEqual([(p["state"], p["turn"]) for p in self.posts], [("blocked", 1), ("cleared", 1), ("blocked", 2)])

    def test_a_second_prompt_of_the_same_turn_pushes_even_inside_the_debounce(self):
        # The debounce key is each block, not each turn: Claude may ask twice in one turn.
        w = self.feed(snap(term(state="working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked"))
        # No turn event this time: the turn is still 1.
        w.consume(iter([status_ev(3, "t1", "working"), status_ev(4, "t1", "blocked")]))
        self.timers.advance(pw.BLOCK_FLOOR + 1)
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared", "blocked"])
        self.assertEqual({p["turn"] for p in self.posts}, {1})
        w.consume(iter([status_ev(5, "t1", "working"), status_ev(6, "t1", "blocked")]))
        self.timers.advance(pw.BLOCK_FLOOR + 1)
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared", "blocked", "cleared", "blocked"])

    def test_a_removed_terminal_forgets_its_pending_push(self):
        self.feed(snap(term(state="working")), status_ev(1, "t1", "done"), ev(2, "removed", "t1", {}))
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_missed_applies_the_fresh_snapshot_and_drops_older_events(self):
        w = self.watcher()
        w.consume(iter([snap(term(state="working"), seq=5)]))
        # The gap hid a block; the missed snapshot says t1 is blocked now.
        w.consume(iter([missed(60, term(state="blocked", kind="permission", turn=2))]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked"])
        # An old status that was still queued (seq not above 60) changes nothing.
        w.consume(iter([status_ev(59, "t1", "working"), status_ev(61, "t1", "blocked")]))
        self.timers.advance(30)
        self.assertEqual(len(self.posts), 1)

    def test_missed_does_not_repeat_a_block_it_already_knew(self):
        w = self.watcher()
        w.consume(iter([snap(term(state="working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        w.consume(iter([missed(30, term(state="blocked", kind="permission", turn=1))]))
        self.assertEqual(len(self.posts), 1)

    def test_missed_forgets_terminals_the_snapshot_no_longer_has(self):
        w = self.watcher()
        w.consume(iter([snap(term(state="working")), missed(9)]))
        self.assertEqual(w.terms, {})

    def test_a_dropped_stream_is_followed_again_and_only_news_pushes(self):
        self.rounds = [
            [snap(term(state="blocked", turn=1), term("t2", state="working"))],  # ends: hc went away
            [snap(term(state="blocked", turn=1), term("t2", state="blocked", turn=1), seq=0)],
        ]
        w = self.watcher()
        with self.assertRaises(KeyboardInterrupt):
            w.run()
        self.timers.advance(5)
        self.assertEqual([p["pane_id"] for p in self.posts], ["t2"])  # t1 was already blocked, t2 is new

    def test_a_failing_start_is_retried_with_backoff(self):
        sleeps = []
        calls = []

        def spawn():
            calls.append(1)
            if len(calls) < 4:
                raise OSError("no hc")
            raise KeyboardInterrupt

        w = pw.CoreWatcher("box", self.endpoints, 20.0, spawn=spawn, schedule=self.timers.schedule, sleep=sleeps.append)
        with self.assertRaises(KeyboardInterrupt):
            w.run()
        self.assertEqual(sleeps, [1.0, 2.0, 4.0])

    def test_garbage_lines_are_skipped(self):
        self.feed(
            "",
            "not json",
            "[1]",
            snap(term(state="working")),
            "{}",
            status_ev(1, "t1", "blocked"),
            turn_ev(2, "t1", 1, "blocked"),
        )
        self.assertEqual(len(self.posts), 1)

    def test_no_endpoints_means_no_push_and_no_crash(self):
        Path(self.endpoints).write_text("# nothing\n")
        self.feed(snap(term(state="working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked"))
        self.assertEqual(self.posts, [])

    def test_a_silent_stream_is_cut_after_the_stall_time(self):
        command = [
            "python3",
            "-c",
            'import time,sys;print(\'{"seq":0,"terminals":[]}\',flush=True);time.sleep(30)',
        ]
        started = time.monotonic()
        lines = list(pw.hc_lines(command, stall=0.5))
        self.assertEqual(len(lines), 1)
        self.assertLess(time.monotonic() - started, 10)

    def test_a_failing_post_or_odd_field_does_not_end_the_watcher(self):
        import http.client

        def post(url, body):
            raise http.client.BadStatusLine("x")

        w = pw.CoreWatcher("box", self.endpoints, 20.0, post=post, schedule=self.timers.schedule, sleep=lambda s: None)
        w.consume(iter([snap(term(state="working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        self.rounds = [
            [
                snap(term(state="working")),
                json.dumps(
                    {
                        "method": "event",
                        "params": {"seq": 9, "type": "status", "terminal": "t1", "data": {"status": ["x"]}},
                    }
                ),
            ]
        ]
        calls = []

        def spawn():
            calls.append(1)
            if len(calls) > 2:
                raise KeyboardInterrupt
            return iter(self.rounds[0])

        w.spawn = spawn
        with self.assertRaises(KeyboardInterrupt):
            w.run()
        self.assertEqual(len(calls), 3)

    def test_the_push_goes_out_without_holding_the_lock(self):
        held = []
        w = pw.CoreWatcher(
            "box",
            self.endpoints,
            20.0,
            post=lambda url, body: held.append(w.lock._is_owned()) or 200,
            schedule=self.timers.schedule,
        )
        w.consume(iter([snap(term(state="working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        self.assertEqual(held, [False])

    def test_a_terminal_that_comes_back_created_again_alerts_on_the_change(self):
        # A machine's line returns: its changed terminals arrive as created, with the news in the record.
        self.feed(snap(term("rohan/t7", state="working"), term(state="working")))
        self.feed(ev(1, "created", "t1", term(state="blocked", kind="permission", turn=2)), w=self.last)
        self.assertEqual([(p["pane_id"], p["state"]) for p in self.posts], [("t1", "blocked")])

    def test_a_new_terminal_created_idle_is_silent(self):
        self.feed(snap(), ev(1, "created", "t1", term(state="idle")))
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_a_finish_waits_for_its_turn_before_it_is_judged_seen(self):
        # The last turn was seen (label 4 = turn 4); the finish is turn 5, but its event is late.
        w = self.feed(snap(term(state="working", turn=4, labels={"herdr.seen": "4"})), status_ev(1, "t1", "done"))
        self.timers.advance(3.1)
        self.assertEqual(self.posts, [])  # not judged against turn 4
        w.consume(iter([turn_ev(2, "t1", 5, "done")]))
        self.timers.advance(5)
        self.assertEqual([p["turn"] for p in self.posts], [5])

    def test_a_finish_whose_turn_never_comes_is_judged_after_a_second_wait(self):
        self.feed(snap(term(state="working", turn=4)), status_ev(1, "t1", "done"))
        self.timers.advance(3.1)
        self.assertEqual(self.posts, [])
        self.timers.advance(2)
        self.assertEqual(len(self.posts), 1)

    def test_only_words_the_core_defines_and_a_short_agent_name_reach_the_push(self):
        self.feed(
            snap(term(state="working", app="x" * 500)),
            status_ev(1, "t1", "blocked", kind="SECRET words", app="x" * 500),
        )
        self.timers.advance(3)
        body = self.posts[0]
        self.assertIsNone(body["kind"])
        self.assertLessEqual(len(body["agent"]), 64)

    def test_the_agent_is_never_taken_from_argv(self):
        t = term(state="working")
        t["status"]["app"] = ""
        self.feed(snap(t), status_ev(1, "t1", "blocked", app=""), turn_ev(2, "t1", 1, "blocked"))
        self.assertIsNone(self.posts[0]["agent"])

    def test_a_bool_is_no_seq_or_turn(self):
        w = self.feed(snap(term(state="working"), seq=5))
        w.consume(iter([ev(True, "title", "t1", {}), turn_ev(6, "t1", True, "done")]))
        self.assertEqual((w.floor, w.terms["t1"]["turn"]), (6, 0))

    def test_bytes_that_are_not_utf8_do_not_break_the_reader(self):
        command = ["python3", "-c", "import sys;sys.stdout.buffer.write(b'\\xff\\n{}\\n')"]
        self.assertEqual(len(list(pw.hc_lines(command, stall=5))), 2)

    def test_the_hc_to_run_can_be_named(self):
        self.assertEqual(pw.make_parser().parse_args(["--core", "--hc", "/opt/hc"]).hc, "/opt/hc")

    def test_the_core_watcher_is_off_unless_asked(self):
        parser = pw.make_parser()
        self.assertFalse(parser.parse_args([]).core)
        self.assertTrue(parser.parse_args(["--core"]).core)

    # -- a failed push is sent again

    def flaky(self, *failures):
        """A post that fails with each of [failures] in turn, then works; every call is kept."""
        calls = []

        def post(url, body):
            calls.append((url, json.loads(body)))
            if len(calls) <= len(failures):
                raise failures[len(calls) - 1]
            return 200

        return calls, post

    def retrying(self, post, **kw):
        w = pw.CoreWatcher(
            "box", self.endpoints, 20.0, post=post, clock=lambda: self.timers.now,
            schedule=self.timers.schedule, sleep=lambda s: None, **kw,
        )  # fmt: skip
        self.last = w
        return w

    def block(self, w, address="t1", turn=1, seq=1):
        w.consume(iter([status_ev(seq, address, "blocked", kind="permission"), turn_ev(seq + 1, address, turn, "blocked")]))

    def test_a_push_that_fails_is_sent_again_after_a_pause(self):
        calls, post = self.flaky(OSError("network is unreachable"))
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        self.assertEqual(len(calls), 1)
        self.timers.advance(pw.RETRY_DELAYS[0] - 0.5)
        self.assertEqual(len(calls), 1)  # not before its pause
        self.timers.advance(1.0)
        self.assertEqual(len(calls), 2)
        self.assertEqual(calls[0], calls[1])  # the same message to the same endpoint
        self.timers.advance(1000)
        self.assertEqual(len(calls), 2)  # it worked: no third try

    def test_an_alert_answered_during_the_pause_is_not_sent_again(self):
        calls, post = self.flaky(OSError("down"))
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        w.consume(iter([status_ev(5, "t1", "working")]))  # answered on the desktop
        self.timers.advance(1000)
        self.assertEqual([c[1]["state"] for c in calls], ["blocked", "cleared"])  # the block's retry is gone

    def test_a_retry_of_an_older_block_is_not_sent_once_a_newer_turn_blocked(self):
        calls, post = self.flaky(OSError("down"))
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w, turn=1)
        w.consume(iter([status_ev(5, "t1", "working")]))
        self.block(w, turn=2, seq=6)
        self.timers.advance(1000)
        blocks = [c[1]["turn"] for c in calls if c[1]["state"] == "blocked"]
        self.assertEqual(blocks, [1, 2])  # the second block went out, the first did not return

    def test_the_tries_are_bounded(self):
        calls, post = self.flaky(*[OSError("down")] * 50)
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        for _ in range(10):  # each try schedules the next one: a pause at a time
            self.timers.advance(1000)
        self.assertEqual(len(calls), 1 + len(pw.RETRY_DELAYS))

    def test_a_refusal_is_not_sent_again_but_a_server_error_is(self):
        import urllib.error

        def http(code):
            return urllib.error.HTTPError("https://push.example/upAbc", code, "x", None, None)

        for code, expected in ((403, 1), (404, 1), (500, 2), (503, 2), (429, 2)):
            with self.subTest(code=code):
                calls, post = self.flaky(http(code))
                w = self.retrying(post)
                w.consume(iter([snap(term(state="working"))]))
                self.block(w)
                self.timers.advance(1000)
                self.assertEqual(len(calls), expected)

    def test_only_a_network_failure_is_sent_again(self):
        import http.client

        for error, expected in (
            (ValueError("bad url"), 1),
            (http.client.InvalidURL("nonnumeric port"), 1),
            (UnicodeEncodeError("ascii", "é", 0, 1, "no"), 1),
            (TimeoutError("slow"), 2),
            (ConnectionResetError("reset"), 2),
            (http.client.RemoteDisconnected("closed"), 2),
        ):
            with self.subTest(error=type(error).__name__):
                calls, post = self.flaky(error)
                w = self.retrying(post)
                w.consume(iter([snap(term(state="working"))]))
                self.block(w)
                self.timers.advance(1000)
                self.assertEqual(len(calls), expected)

    def test_the_log_never_prints_an_errors_message(self):
        # An error's text can carry the URL, whose last part is the phone's topic (a write capability).
        lines = []
        calls, post = self.flaky(OSError("https://push.example/upSECRETTOPIC refused"))
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        with mock.patch.object(pw, "log", lines.append):
            self.block(w)
        self.assertTrue(any("failed" in line for line in lines))
        self.assertNotIn("SECRETTOPIC", " ".join(lines))

    def test_only_the_endpoint_that_failed_is_tried_again(self):
        Path(self.endpoints).write_text("https://a.example/upA\nhttps://b.example/upB\n")
        calls = []

        def post(url, body):
            calls.append(url)
            if url.startswith("https://b.") and calls.count(url) == 1:
                raise OSError("down")
            return 200

        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        self.timers.advance(1000)
        self.assertEqual(calls, ["https://a.example/upA", "https://b.example/upB", "https://b.example/upB"])

    def test_an_endpoint_removed_during_the_pause_is_not_tried_again(self):
        calls, post = self.flaky(OSError("down"))
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        Path(self.endpoints).write_text("")
        self.timers.advance(1000)
        self.assertEqual(len(calls), 1)

    def test_the_queue_is_bounded(self):
        calls, post = self.flaky(*[OSError("down")] * 500)
        w = self.retrying(post)
        count = pw.RETRY_MAX + 5
        w.consume(iter([snap(*[term(address=f"t{i}", state="working") for i in range(count)])]))
        for i in range(count):
            self.block(w, address=f"t{i}", seq=1 + 2 * i)
        self.assertEqual(len(calls), count)
        self.assertEqual(w.retries, pw.RETRY_MAX)  # the rest were dropped, and said so
    # -- an answered question clears its notice

    def blocked_and_pushed(self, **kw):
        w = self.feed(snap(term(state="working", **kw)), status_ev(1, "t1", "blocked", kind="permission"), turn_ev(2, "t1", 1, "blocked"))
        self.assertEqual([p["state"] for p in self.posts], ["blocked"])
        return w

    def test_a_block_answered_elsewhere_pushes_cleared(self):
        w = self.blocked_and_pushed()
        w.consume(iter([status_ev(3, "t1", "working")]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])
        cleared = self.posts[1]
        self.assertEqual((cleared["pane_id"], cleared["session"], cleared["turn"], cleared["kind"]), ("t1", "@core", 1, None))
        self.assertEqual(set(cleared), set(self.posts[0]))  # the same fields, ids and labels only
        self.assertNotIn("SECRET", json.dumps(cleared))

    def test_a_block_that_ends_by_finishing_still_clears_a_notice_the_finish_may_not_replace(self):
        # A finish somebody looked at pushes nothing, and the phone's Needs you would stay.
        w = self.blocked_and_pushed(labels={"herdr.seen": "9"})
        w.consume(iter([status_ev(3, "t1", "idle"), turn_ev(4, "t1", 1, "idle")]))
        self.timers.advance(10)
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])

    def test_error_answered_clears_too_and_blocked_to_error_does_not(self):
        w = self.feed(snap(term(state="working")), status_ev(1, "t1", "error"), turn_ev(2, "t1", 1, "error"))
        w.consume(iter([status_ev(3, "t1", "blocked", kind="permission")]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked"])  # still needs you: nothing to clear
        w.consume(iter([status_ev(4, "t1", "working")]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])

    def test_a_block_that_never_went_out_clears_nothing(self):
        w = self.watcher()
        w.consume(iter([snap(term(state="working")), status_ev(1, "t1", "blocked"), status_ev(2, "t1", "working")]))
        self.timers.advance(5)
        self.assertEqual(self.posts, [])

    def test_a_block_there_at_start_is_not_ours_to_clear(self):
        w = self.feed(snap(term(state="blocked", kind="permission", turn=3)))
        w.consume(iter([status_ev(1, "t1", "working")]))
        self.timers.advance(10)
        self.assertEqual(self.posts, [])

    def test_a_helper_and_a_remote_terminal_never_push_cleared(self):
        helper = term("t2", state="working", parent="t1")
        w = self.feed(snap(term("t1", state="idle"), helper), status_ev(1, "t2", "blocked"), turn_ev(2, "t2", 1, "blocked"))
        w.consume(iter([status_ev(3, "t2", "working"), ev(4, "created", "box2/t7", term("box2/t7", state="blocked"))]))
        w.consume(iter([status_ev(5, "box2/t7", "working")]))
        self.timers.advance(30)
        self.assertEqual(self.posts, [])

    def test_cleared_is_sent_once_per_block(self):
        w = self.blocked_and_pushed()
        w.consume(iter([status_ev(3, "t1", "working"), status_ev(4, "t1", "working"), status_ev(5, "t1", "idle")]))
        self.timers.advance(10)
        self.assertEqual([p["state"] for p in self.posts].count("cleared"), 1)

    def test_a_removed_terminal_is_forgotten_and_a_new_one_of_that_address_starts_clean(self):
        w = self.blocked_and_pushed()
        w.consume(iter([ev(3, "removed", "t1", {}), ev(4, "created", "t1", term(state="working")), status_ev(5, "t1", "idle")]))
        self.timers.advance(10)
        # The closed terminal's notice came down once; the new terminal of that address announced nothing to clear.
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])

    def test_a_missed_snapshot_that_shows_the_block_answered_clears_it(self):
        w = self.blocked_and_pushed()
        w.consume(iter([missed(9, term(state="working", turn=1))]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])

    # -- a failed clearing is sent again, like any push

    def cleared_fails(self, times=1):
        """A post that works for everything but the first [times] `cleared` bodies; every call is kept."""
        calls = []

        def post(url, body):
            msg = json.loads(body)
            calls.append(msg)
            if msg["state"] == "cleared" and sum(c["state"] == "cleared" for c in calls) <= times:
                raise OSError("down")
            return 200

        return calls, post

    def test_a_failed_cleared_is_sent_again(self):
        calls, post = self.cleared_fails()
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        w.consume(iter([status_ev(5, "t1", "working")]))
        self.assertEqual([c["state"] for c in calls], ["blocked", "cleared"])
        self.timers.advance(pw.RETRY_DELAYS[0] + 1)
        self.assertEqual([c["state"] for c in calls], ["blocked", "cleared", "cleared"])
        self.timers.advance(1000)
        self.assertEqual(len(calls), 3)  # it worked: no fourth

    def test_a_failed_cleared_is_not_sent_again_once_the_terminal_blocked_again(self):
        calls, post = self.cleared_fails()
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        w.consume(iter([status_ev(5, "t1", "working")]))
        self.block(w, turn=2, seq=6)  # a newer block: the old clearing would take its notice down
        self.timers.advance(1000)
        self.assertEqual([c["state"] for c in calls], ["blocked", "cleared", "blocked"])

    def test_a_failed_cleared_is_still_sent_again_when_the_terminal_is_gone(self):
        calls, post = self.cleared_fails()
        w = self.retrying(post)
        w.consume(iter([snap(term(state="working"))]))
        self.block(w)
        w.consume(iter([status_ev(5, "t1", "working"), ev(6, "removed", "t1", {})]))
        self.timers.advance(pw.RETRY_DELAYS[0] + 1)
        self.assertEqual([c["state"] for c in calls], ["blocked", "cleared", "cleared"])

    # -- a flapping terminal cannot push without limit, and a closed one clears its notice

    def test_a_terminal_that_flaps_cannot_push_without_limit(self):
        w = self.feed(snap(term(state="working")))
        seq = 1
        for _ in range(5):  # blocked and answered, five times in ten seconds
            w.consume(iter([status_ev(seq, "t1", "blocked", kind="permission"), turn_ev(seq + 1, "t1", 1, "blocked")]))
            w.consume(iter([status_ev(seq + 2, "t1", "working")]))
            seq += 3
            self.timers.advance(2)
        self.timers.advance(30)
        # One block per floor at most, and a clearing only for a block that went out.
        self.assertLessEqual(len([p for p in self.posts if p["state"] == "blocked"]), 10 / pw.BLOCK_FLOOR + 1)
        self.assertLessEqual(len(self.posts), 2 * (10 / pw.BLOCK_FLOOR + 1))
        self.assertEqual([p["state"] for p in self.posts].count("blocked"), [p["state"] for p in self.posts].count("cleared"))

    def test_a_second_block_inside_the_floor_is_not_lost_while_it_still_waits(self):
        w = self.blocked_and_pushed()
        w.consume(iter([status_ev(3, "t1", "working"), status_ev(4, "t1", "blocked", kind="question"), turn_ev(5, "t1", 1, "blocked")]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])  # held, not dropped
        self.timers.advance(pw.BLOCK_FLOOR + 1)
        self.assertEqual([(p["state"], p["kind"]) for p in self.posts], [("blocked", "permission"), ("cleared", None), ("blocked", "question")])

    def test_a_held_block_answered_before_the_floor_ends_pushes_nothing(self):
        w = self.blocked_and_pushed()
        w.consume(iter([status_ev(3, "t1", "working"), status_ev(4, "t1", "blocked"), status_ev(5, "t1", "working")]))
        self.timers.advance(30)
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])

    def test_a_closed_terminal_clears_the_notice_of_its_announced_block(self):
        w = self.blocked_and_pushed()
        w.consume(iter([ev(3, "removed", "t1", {})]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])
        self.assertEqual(self.posts[1]["pane_id"], "t1")

    def test_a_terminal_gone_from_a_fresh_snapshot_clears_it_too(self):
        w = self.blocked_and_pushed()
        w.consume(iter([missed(9)]))
        self.assertEqual([p["state"] for p in self.posts], ["blocked", "cleared"])

    def test_a_closed_terminal_with_no_announced_block_clears_nothing(self):
        w = self.feed(snap(term(state="working")))
        w.consume(iter([ev(1, "removed", "t1", {})]))
        self.assertEqual(self.posts, [])

    def test_a_push_carries_its_time_in_milliseconds_too(self):
        with mock.patch.object(pw.time, "time", lambda: 1795751260.123):
            w = self.blocked_and_pushed()
        self.assertEqual((self.posts[0]["ts"], self.posts[0]["ts_ms"]), (1795751260, 1795751260123))

    def test_a_block_after_a_clearing_is_strictly_newer_in_milliseconds(self):
        # Both in the same millisecond of the same second: the phone must still tell which came last.
        with mock.patch.object(pw.time, "time", lambda: 1795751260.5):
            w = self.blocked_and_pushed()
            w.consume(iter([status_ev(3, "t1", "working")]))
            self.timers.advance(pw.BLOCK_FLOOR + 1)
            w.consume(iter([status_ev(4, "t1", "blocked", kind="permission"), turn_ev(5, "t1", 2, "blocked")]))
            self.timers.advance(pw.BLOCK_FLOOR + 1)
        states = [(p["state"], p["ts"], p["ts_ms"]) for p in self.posts]
        self.assertEqual([s[0] for s in states], ["blocked", "cleared", "blocked"])
        self.assertEqual({s[1] for s in states}, {1795751260})
        self.assertLess(states[1][2], states[2][2])

    def test_a_clock_stepped_back_never_lowers_a_terminals_times(self):
        now = [1000.5]
        with mock.patch.object(pw.time, "time", lambda: now[0]):
            w = self.blocked_and_pushed()
            now[0] = 1000.6
            w.consume(iter([status_ev(3, "t1", "working")]))
            now[0] = 900.0  # the clock steps back
            self.timers.advance(pw.BLOCK_FLOOR + 1)
            w.consume(iter([status_ev(4, "t1", "blocked", kind="permission"), turn_ev(5, "t1", 2, "blocked")]))
            self.timers.advance(pw.BLOCK_FLOOR + 1)
            now[0] = 900.2
            w.consume(iter([status_ev(6, "t1", "working")]))
        times = [(p["state"], p["ts_ms"]) for p in self.posts]
        self.assertEqual([t[0] for t in times], ["blocked", "cleared", "blocked", "cleared"])
        self.assertLess(times[1][1], times[2][1])  # the new block is after the clearing before it
        self.assertLessEqual(times[2][1], times[3][1])  # and a later clearing is not before the block it clears
        self.assertGreaterEqual(times[3][1], times[1][1])


class HealthTest(unittest.TestCase):
    """The watcher says how it is: a state file, a check that fails when it is deaf, a systemd watchdog."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.endpoints = os.path.join(self.tmp.name, "push-endpoints")
        Path(self.endpoints).write_text("https://push.example/upAbc\n")
        self.state_path = os.path.join(self.tmp.name, "state", "push-watch.json")
        self.now = 10_000.0
        self.timers = Timers()
        self.posts = []

    def tearDown(self):
        self.tmp.cleanup()

    def state(self, mode="core"):
        return pw.State(self.state_path, mode=mode, wall=lambda: self.now)

    def watcher(self, state=None, post=None):
        return pw.CoreWatcher(
            "box", self.endpoints, 20.0,
            post=post or (lambda url, body: self.posts.append(body) or 200),
            schedule=self.timers.schedule, sleep=lambda s: None, clock=lambda: self.now,
            state=state, wall=lambda: self.now,
        )  # fmt: skip

    def written(self):
        return json.loads(Path(self.state_path).read_text())

    def test_the_state_file_says_who_runs_and_what_it_saw(self):
        w = self.watcher(state=self.state())
        w.consume(iter([snap(term("t1", "working"), term("t2")), HEARTBEAT]))
        got = self.written()
        self.assertEqual(got["sha256"], hashlib.sha256(SCRIPT.read_bytes()).hexdigest())
        self.assertEqual((got["mode"], got["terminals"], got["endpoints"]), ("core", 2, 1))
        self.assertEqual((got["last_snapshot_at"], got["last_hc_line_at"], got["updated"]), (self.now, self.now, self.now))
        self.assertEqual(os.stat(self.state_path).st_mode & 0o777, 0o600)
        self.assertNotIn("push.example", json.dumps(got))  # an endpoint URL is a write capability: never in the file

    def test_the_last_push_result_is_kept_and_a_failure_too(self):
        w = self.watcher(state=self.state())
        w.consume(iter([snap(term("t1", "working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        self.assertEqual(self.written()["last_post"], {"at": self.now, "ok": True, "detail": "200"})

        def refuse(url, body):
            raise OSError("no route")

        w = self.watcher(state=self.state(), post=refuse)
        w.consume(iter([snap(term("t1", "working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        self.assertEqual(self.written()["last_post"], {"at": self.now, "ok": False, "detail": "OSError"})

    def test_a_wrong_hc_path_is_written_down_and_the_check_calls_it_deaf(self):
        st = self.state()
        w = self.watcher(state=st)

        def spawn():
            if self.now > 10_000.0 + pw.DEAF_AFTER + 5:
                raise KeyboardInterrupt
            self.now += 30
            raise FileNotFoundError(2, "No such file or directory: '/nowhere/hc'")

        w.spawn = spawn
        with self.assertRaises(KeyboardInterrupt):
            w.run()
        got = self.written()
        self.assertIn("FileNotFoundError", got["last_error"])
        code, line = pw.check_state(got, self.now)
        self.assertNotEqual(code, 0)
        self.assertIn("deaf", line)

    def healthy(self, **over):
        got = {
            "sha256": "x", "mode": "core", "terminals": 3, "endpoints": 1, "last_error": None,
            "last_snapshot_at": self.now - 100, "last_hc_line_at": self.now - 5, "updated": self.now - 5,
            "last_post": None,
        }  # fmt: skip
        got.update(over)
        return got

    def test_the_check_passes_for_a_watcher_that_hears_and_has_endpoints(self):
        self.assertEqual(pw.check_state(self.healthy(), self.now)[0], 0)

    def test_the_check_fails_when_the_stream_went_quiet(self):
        late = self.now - pw.DEAF_AFTER - 1
        for fields in ({"last_hc_line_at": late}, {"last_hc_line_at": None}):
            with self.subTest(fields=fields):
                code, line = pw.check_state(self.healthy(**fields), self.now)
                self.assertNotEqual(code, 0)
                self.assertIn("deaf", line)

    def test_the_check_fails_with_no_endpoints_or_no_snapshot_or_no_state(self):
        self.assertNotEqual(pw.check_state(self.healthy(endpoints=0), self.now)[0], 0)
        self.assertNotEqual(pw.check_state(self.healthy(last_snapshot_at=None), self.now)[0], 0)
        self.assertNotEqual(pw.check_state(None, self.now)[0], 0)

    def test_the_check_fails_when_the_state_itself_is_old(self):
        old = self.now - pw.STATE_STALE - 1
        code, line = pw.check_state(self.healthy(updated=old), self.now)
        self.assertNotEqual(code, 0)
        self.assertIn("not running", line)

    def test_check_reads_the_state_file_and_exits_with_the_verdict(self):
        st = self.state()
        w = self.watcher(state=st)
        w.consume(iter([snap(term("t1", "working")), HEARTBEAT]))
        with mock.patch.object(pw.time, "time", lambda: self.now):
            self.assertEqual(pw.main(["--check", "--state", self.state_path]), 0)
            self.now += pw.STATE_STALE + 1
            self.assertNotEqual(pw.main(["--check", "--state", self.state_path]), 0)
        self.assertNotEqual(pw.main(["--check", "--state", os.path.join(self.tmp.name, "missing.json")]), 0)

    def heart(self):
        path = os.path.join(self.tmp.name, "notify.sock")
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
        sock.bind(path)
        sock.setblocking(False)
        self.addCleanup(sock.close)
        env = {"NOTIFY_SOCKET": path, "WATCHDOG_USEC": "90000000"}
        ticks = iter(range(0, 10_000, 10))
        return sock, pw.Heart(env=env, clock=lambda: next(ticks))

    def pings(self, sock):
        got = []
        while True:
            try:
                got.append(sock.recv(64))
            except BlockingIOError:
                return got

    class Stops:
        """An event that says "keep going" [times] times, then "stop"."""

        def __init__(self, times):
            self.left = times

        def wait(self, seconds):
            self.left -= 1
            return self.left < 0

    def test_the_process_feeds_the_watchdog_whatever_hc_does(self):
        # Deafness is for --check and the state file to say: a restart of the whole process (the TUI watchers too)
        # loses the blocks it knows, and a deaf core watcher restarted is deaf again.
        sock, heart = self.heart()
        heart.pulse(self.Stops(2))
        self.assertEqual(self.pings(sock), [b"WATCHDOG=1"] * 3)

    def test_hc_lines_do_not_decide_the_watchdog(self):
        sock, heart = self.heart()
        w = self.watcher(state=self.state())
        w.consume(iter(["not json", HEARTBEAT]))
        self.assertEqual(self.pings(sock), [])

    def test_the_watchdog_is_fed_at_most_every_few_seconds(self):
        sock, heart = self.heart()
        heart.clock = lambda: 100.0
        heart.beat()
        heart.beat()
        self.assertEqual(len(self.pings(sock)), 1)

    def test_no_notify_socket_means_no_pings_and_no_crash(self):
        pw.Heart(env={}, clock=lambda: self.now).pulse(self.Stops(2))

    def test_the_unit_file_starts_core_with_its_hc_and_a_watchdog_longer_than_the_heartbeat(self):
        unit = (SCRIPT.parent / "mercurio-push-watch.service").read_text()
        self.assertIn("ExecStart=%h/.local/bin/mercurio-push-watch --core --hc %h/.local/bin/hc", unit)
        self.assertIn("NotifyAccess=main", unit)
        watchdog = int(next(l for l in unit.splitlines() if l.startswith("WatchdogSec=")).split("=")[1])
        self.assertGreater(watchdog, 3 * pw.PULSE_EVERY)  # the process pings every PULSE_EVERY seconds

    def test_an_endpoints_path_that_cannot_be_read_is_no_endpoints_not_a_crash(self):
        os.mkdir(os.path.join(self.tmp.name, "dir"))
        self.assertEqual(pw.read_endpoints(os.path.join(self.tmp.name, "dir")), [])
        bad = os.path.join(self.tmp.name, "bad")
        Path(bad).write_bytes(b"https://a.example/\xff\xfe\n")
        self.assertEqual(pw.read_endpoints(bad), [])
        with mock.patch("builtins.open", side_effect=PermissionError("no")):
            self.assertEqual(pw.read_endpoints(self.endpoints), [])

    def test_the_core_watcher_lives_on_with_a_directory_for_endpoints(self):
        self.endpoints = os.path.join(self.tmp.name, "a-directory")
        os.mkdir(self.endpoints)
        w = self.watcher(state=self.state())
        w.spawn = iter([iter([snap(term("t1", "working")), HEARTBEAT]), iter([])]).__next__
        calls = []

        def stop(seconds):
            calls.append(seconds)
            if len(calls) > 1:
                raise KeyboardInterrupt

        w.sleep = stop
        with self.assertRaises(KeyboardInterrupt):  # only the test's own stop ends it
            w.run()
        self.assertEqual(self.written()["endpoints"], 0)

    def test_a_state_that_fails_to_update_never_stops_the_stream(self):
        st = self.state()
        st.update = mock.Mock(side_effect=RuntimeError("disk"))
        w = self.watcher(state=st)
        w.consume(iter([snap(term("t1", "working")), HEARTBEAT, status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        self.assertEqual(len(self.posts), 1)

    def test_the_death_of_the_core_thread_ends_the_process_non_zero(self):
        class Dying:
            def run(self):
                raise RuntimeError("boom")

        ended = []
        pw.run_core(Dying(), ended.append)
        self.assertEqual(ended, [1])

    def test_check_says_which_state_file_it_looked_for(self):
        import contextlib
        import io

        missing = os.path.join(self.tmp.name, "nowhere", "push-watch.json")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = pw.main(["--check", "--state", missing])
        self.assertNotEqual(code, 0)
        self.assertIn(missing, out.getvalue())

    def test_a_bad_endpoint_line_is_skipped_and_counted_not_fatal(self):
        Path(self.endpoints).write_text("http://[bad\n# a comment\nhttps://push.example/upAbc\nhttp://[also\n")
        self.assertEqual(pw.read_endpoints(self.endpoints), ["https://push.example/upAbc"])
        w = self.watcher(state=self.state())
        w.consume(iter([snap(term("t1", "working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        self.assertEqual(len(self.posts), 1)  # the good endpoint still gets the alert
        got = self.written()
        self.assertEqual((got["endpoints"], got["endpoint_errors"]), (1, 2))

    def test_a_core_thread_that_makes_no_progress_is_not_fresh(self):
        w = self.watcher()
        self.assertTrue(w.fresh())
        self.now += pw.PROGRESS_FRESH + 1
        self.assertFalse(w.fresh())
        w.consume(iter(["not json"]))  # any line read is progress
        self.assertTrue(w.fresh())

    def test_each_line_read_after_a_quiet_spell_is_progress(self):
        stamps = []
        w = self.watcher(post=lambda url, body: stamps.append(w.fresh()) or 200)
        w.consume(iter([snap(term("t1", "working")), status_ev(1, "t1", "blocked"), turn_ev(2, "t1", 1, "blocked")]))
        self.now += pw.PROGRESS_FRESH + 1
        self.assertFalse(w.fresh())
        w.consume(iter([status_ev(3, "t1", "working"), status_ev(4, "t1", "blocked"), turn_ev(5, "t1", 2, "blocked")]))
        self.assertTrue(w.fresh())

    def test_a_failing_hc_retried_with_backoff_is_alive(self):
        w = self.watcher()
        rounds = []

        def spawn():
            rounds.append(1)
            if len(rounds) > 2:
                raise KeyboardInterrupt
            self.now += pw.PROGRESS_FRESH - 5
            raise OSError("down")

        w.spawn = spawn
        with self.assertRaises(KeyboardInterrupt):
            w.run()
        self.assertTrue(w.fresh())  # a failing hc, retried with backoff, is alive

    def test_the_watchdog_is_fed_only_while_the_core_thread_is_fresh(self):
        path = os.path.join(self.tmp.name, "n2.sock")
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
        sock.bind(path)
        sock.setblocking(False)
        self.addCleanup(sock.close)
        fresh = [True, True, False, False, True]
        ticks = iter(range(0, 10_000, 10))
        heart = pw.Heart(
            env={"NOTIFY_SOCKET": path, "WATCHDOG_USEC": "90000000"}, clock=lambda: next(ticks), alive=lambda: fresh.pop(0)
        )
        heart.pulse(self.Stops(4))
        self.assertEqual(self.pings(sock), [b"WATCHDOG=1"] * 3)

    def test_check_names_the_path_when_the_state_is_not_an_object(self):
        import contextlib
        import io

        os.makedirs(os.path.dirname(self.state_path), exist_ok=True)
        Path(self.state_path).write_text("[1, 2]")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = pw.main(["--check", "--state", self.state_path])
        self.assertNotEqual(code, 0)
        self.assertIn(self.state_path, out.getvalue())

    def test_check_survives_a_corrupt_deeply_nested_state_file(self):
        import contextlib
        import io

        os.makedirs(os.path.dirname(self.state_path), exist_ok=True)
        Path(self.state_path).write_text("[" * 200_000 + "]" * 200_000)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = pw.main(["--check", "--state", self.state_path])
        self.assertEqual(code, 2)
        self.assertIn("not running", out.getvalue())
        self.assertIn(self.state_path, out.getvalue())


if __name__ == "__main__":
    unittest.main()
