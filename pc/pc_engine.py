#!/usr/bin/env python3
"""ChessPilot desktop engine. Python 3.8+, no external packages.

One UTF-8 JSON object per line. "info" advertises protocol 2, "ping" replies
with "pong". "analyse" and "ponder" accept id, fen, movetimeMs and depth.
A positive depth wins, then an explicit move time, then the server defaults.
"analyse" also accepts searchMoves. "ponder" requires ponderMove and streams
completed principal variations as ponder_info. A bounded search runs to its
requested limit and autoResult optionally delivers the final reply immediately.
Legacy clients retrieve it via ponderhit. Results echo the original search id.
"stop" drains any outstanding search before returning a stopped acknowledgement.

Connect only on a trusted LAN. See README.md for resource and access settings.
"""
import argparse
from contextlib import suppress
import hashlib
import json
import os
import re
import select
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ENGINE_DIR = HERE / "engine"
SF19_WIN_URL = (
    "https://github.com/official-stockfish/Stockfish/releases/download/sf_19/"
    "stockfish-windows-x86-64-universal.zip"
)
SF19_SHA256 = "3c8bf1f9ea66a09350a40df4f632288285ac206d99f33ab5842c408fc30b48a7"
BINARY_NAME = "stockfish-windows-x86-64-universal.exe"
MOVE = re.compile(r"[a-h][1-8][a-h][1-8][qrbn]?")
MAX_FRAME = 16384
MAX_MOVETIME = 180000
MAX_DEPTH = 128
MAX_REVERSIBLE_PLIES = 75 * 2


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def find_engine_binary():
    binaries = sorted(e for e in ENGINE_DIR.rglob("*.exe") if "stockfish" in e.name.lower())
    return next((p for p in binaries if p.name == BINARY_NAME), binaries[0] if binaries else None)


def download_engine():
    """Install only the verified SF19 executable. Failed transfers leave no partial binary."""
    ENGINE_DIR.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ENGINE_DIR) as work:
        archive = Path(work, "download.zip")
        sha = hashlib.sha256()
        with urllib.request.urlopen(SF19_WIN_URL, timeout=30) as src, archive.open("wb") as out:
            while True:
                chunk = src.read(1024 * 1024)
                if not chunk:
                    break
                if out.tell() + len(chunk) > 96 * 1024 * 1024:
                    raise ValueError("unexpected Stockfish archive size")
                sha.update(chunk)
                out.write(chunk)
        if sha.hexdigest() != SF19_SHA256:
            raise ValueError("Stockfish 19 SHA-256 mismatch")
        staged = Path(work, "verified.tmp")
        with zipfile.ZipFile(archive) as z, z.open("stockfish/" + BINARY_NAME) as src, staged.open("wb") as out:
            shutil.copyfileobj(src, out)
        target = ENGINE_DIR / BINARY_NAME
        staged.replace(target)
        return target


def ensure_engine(explicit):
    if explicit:
        path = Path(explicit).expanduser().resolve()
        if not path.is_file():
            sys.exit(f"engine not found: {path}")
        return path
    if os.name != "nt":
        path = shutil.which("stockfish")
        if path:
            return Path(path)
        sys.exit("Install Stockfish or pass --engine PATH")
    found = find_engine_binary()
    if found:
        return found
    log("downloading Stockfish 19 from the official release...")
    try:
        return download_engine()
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as exc:
        sys.exit(f"download failed ({exc}). Get Stockfish from "
                 "https://stockfishchess.org/download/ and pass --engine PATH")


def error(rid, message):
    return {"t": "error", "id": rid, "message": message}


def valid_move(move):
    return isinstance(move, str) and MOVE.fullmatch(move) is not None and move[:2] != move[2:4]


def valid_position(fen):
    """Validate the standard-chess subset used by the phone before writing UCI."""
    if not isinstance(fen, str) or not 20 <= len(fen) <= 110 or not fen.isascii():
        return False
    parts = fen.split(" ")
    if len(parts) != 6:
        return False
    layout, turn, castle, ep, half, full = parts
    if turn not in ("w", "b"):
        return False
    if castle != "-" and (not re.fullmatch("[KQkq]{1,4}", castle) or len(set(castle)) != len(castle)):
        return False
    if ep != "-" and not re.fullmatch("[a-h]" + ("6" if turn == "w" else "3"), ep):
        return False
    if not (half.isdigit() and full.isdigit() and 0 <= int(half) <= 32767 and 0 <= int(full) <= 100000):
        return False
    ranks = layout.split("/")
    if len(ranks) != 8:
        return False
    board = {}
    for rank, row in enumerate(reversed(ranks)):
        file = 0
        for c in row:
            if c in "12345678":
                file += int(c)
            elif c in "PNBRQKpnbrqk":
                if rank in (0, 7) and c in "pP":
                    return False
                board[file, rank] = c
                file += 1
            else:
                return False
        if file != 8:
            return False
    for king, pawn, queen, rook, knight, bishop in ("KPQRNB", "kpqrnb"):
        extra = sum(max(0, layout.count(piece) - 2) for piece in (rook, knight, bishop))
        extra += max(0, layout.count(queen) - 1)
        if layout.count(king) != 1 or extra + layout.count(pawn) > 8:
            return False
    # Stockfish exits if the non-moving side's king can be captured.
    white = turn == "w"
    target = "k" if white else "K"
    x, y = next(square for square, piece in board.items() if piece == target)
    for (f, r), c in board.items():
        if c.isupper() != white:
            continue
        dx, dy = x - f, y - r
        a, b = abs(dx), abs(dy)
        piece = c.lower()
        if (piece == "p" and a == 1 and dy == (1 if white else -1) or
                piece == "n" and a * b == 2 or piece == "k" and max(a, b) == 1):
            return False
        if (piece in "rq" and not a * b) or (piece in "bq" and a == b):
            length = max(a, b)
            if all((f + dx * i // length, r + dy * i // length) not in board for i in range(1, length)):
                return False
    return True


def position_command(fen, root=None, moves=None):
    """The phone supplies only a verified reversible suffix. Check the UCI
    grammar, ply counters and bounds here before handing the line to Stockfish."""
    if root is None and moves is None:
        return "position fen " + fen
    if not (valid_position(root) and isinstance(moves, list) and 1 <= len(moves) <= MAX_REVERSIBLE_PLIES and
            all(valid_move(m) for m in moves)):
        return None
    start, current = root.split(), fen.split()

    def ply(fields):
        return int(fields[5]) * 2 + (fields[1] == "b")

    if int(start[4]) + len(moves) != int(current[4]) or ply(start) + len(moves) != ply(current):
        return None
    return "position fen " + root + " moves " + " ".join(moves)


class Search:
    """All output until the next bestmove belongs to this request alone."""

    def __init__(self, rid, ponder, seconds, update, complete):
        self.rid = rid
        self.ponder = ponder
        self.deadline = time.monotonic() + seconds
        self.update = update
        self.complete = complete
        self.done = threading.Event()
        self.cancelled = False
        self.fen = None
        self.pv = None
        self.mate = False
        self.result = None

    def consume(self, line):
        if line.startswith("bestmove "):
            try:
                if not self.cancelled:
                    self.finish(line)
                    if self.complete:
                        self.complete(self.result)
            finally:
                self.done.set()
            return
        if self.cancelled:
            return
        if line.startswith("Fen: "):
            self.fen = line[5:].strip()
            return
        if not line.startswith("info depth ") or (self.ponder and self.fen is None):
            return
        if line.startswith("info depth 0 "):
            self.mate = " score mate 0" in line
        if " pv " not in line or "lowerbound" in line or "upperbound" in line:
            return
        head, variation = line.split(" pv ", 1)
        words = head.split()
        moves = variation.split(None, 2)
        if not moves or not valid_move(moves[0]):
            return
        try:
            depth = int(words[2])
            index = words.index("score")
            kind, value = words[index + 1], int(words[index + 2])
            if kind not in ("mate", "cp") or depth <= 0:
                return
            self.pv = dict(uci=moves[0], ponder=moves[1] if len(moves) > 1 and valid_move(moves[1]) else None,
                           scoreCp=value * 10000 if kind == "mate" else value, isMate=kind == "mate", depth=depth)
            for key, label in (("nodes", "nodes"), ("nps", "nps"), ("time", "timeMs")):
                if key in words:
                    self.pv[label] = int(words[words.index(key) + 1])
        except (ValueError, IndexError):
            return
        if self.update:
            self.update(dict(self.pv, t="ponder_info", id=self.rid, fen=self.fen))

    def finish(self, line):
        words = line.split()
        move = words[1] if len(words) > 1 else ""
        terminal = move in ("0000", "(none)")
        if not (terminal or valid_move(move)) or (self.ponder and self.fen is None):
            self.result = error(self.rid, "bad engine reply")
            return
        pv = self.pv if self.pv and self.pv["uci"] == move else {}
        self.result = dict({"depth": 0, "scoreCp": 0 if terminal else None, "isMate": terminal and self.mate},
                           **pv)
        prediction = words[3] if len(words) > 3 and words[2] == "ponder" and valid_move(words[3]) else None
        self.result.update(t="result", id=self.rid, uci="(none)" if terminal else move, ponder=prediction)
        if self.fen:
            self.result["fen"] = self.fen


class Engine:
    """One serialized UCI stream per connection. Only the stdout thread reads
    replies. The command owner waits for bestmove before replacing a search."""

    def __init__(self, binary, threads, hash_mb, movetime_ms, depth):
        self.binary = str(binary)
        self.threads = threads
        self.hash_mb = hash_mb
        self.movetime_ms = movetime_ms
        self.depth = depth
        self.lock = threading.RLock()
        self.proc = None
        self.reader = None
        self.current = None
        self.engine_name = "Stockfish"
        self.ponder_event = threading.Event()

    def start(self):
        with self.lock:
            if self.proc is not None:
                self.stop()
            proc = self.proc = subprocess.Popen(
                [self.binary], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", bufsize=1,
                # Ctrl+C belongs to the server. Give it a chance to stop the
                # reader and reap each child with a normal UCI quit first.
                start_new_session=os.name == "posix",
                creationflags=subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0,
            )
            uci, ready = threading.Event(), threading.Event()
            self.reader = threading.Thread(target=self._read_loop, args=(proc, uci, ready),
                                           name="stockfish-output", daemon=True)
            self.reader.start()
            try:
                self._send("uci")
                if not uci.wait(15) or proc.poll() is not None:
                    raise RuntimeError("engine failed to initialize")
                self._send(f"setoption name Threads value {self.threads}")
                self._send(f"setoption name Hash value {self.hash_mb}")
                self._send("isready")
                if not ready.wait(15) or proc.poll() is not None:
                    raise RuntimeError("engine failed to configure")
            except BaseException:
                self.stop()
                raise
            log(f"engine up: {self.engine_name} ({self.threads} threads, {self.hash_mb} MB)")

    def stop(self):
        with self.lock:
            proc, self.proc = self.proc, None
            job, self.current = self.current, None
            if job:
                job.cancelled = True
                job.done.set()
            if proc is None:
                return
            try:
                if proc.poll() is None:
                    proc.stdin.write("quit\n")
                    proc.stdin.flush()
                    proc.wait(timeout=1)
            except (OSError, ValueError, subprocess.TimeoutExpired):
                with suppress(ProcessLookupError):
                    proc.kill()
                proc.wait(timeout=3)
            finally:
                if self.reader is not threading.current_thread():
                    self.reader.join(timeout=1)
                # A killed engine can also break the implicit flush in close().
                # Always release both pipe handles, even on that path.
                for pipe in (proc.stdin, proc.stdout):
                    with suppress(OSError, ValueError):
                        pipe.close()

    def restart(self):
        self.start()

    def _send(self, cmd):
        if "\n" in cmd or "\r" in cmd:
            raise ValueError("invalid command")
        self.proc.stdin.write(cmd + "\n")
        self.proc.stdin.flush()

    def _read_loop(self, proc, uci, ready):
        try:
            for raw in proc.stdout:
                if proc is not self.proc:
                    return
                line = raw.strip()
                if line.startswith("id name "):
                    self.engine_name = line[8:128]
                elif line == "uciok":
                    uci.set()
                elif line == "readyok":
                    ready.set()
                else:
                    job = self.current
                    if job is not None and not job.done.is_set():
                        job.consume(line)
        except (OSError, ValueError) as exc:
            if proc is self.proc:
                log(f"engine stream closed: {exc}")
        finally:
            if proc is self.proc:
                job = self.current
                if job and not job.done.is_set():
                    job.result = error(job.rid, "engine exited")
                    job.done.set()
                    if job.complete and not job.cancelled:
                        try:
                            job.complete(job.result)
                        except OSError:
                            pass
                if proc.poll() is None:
                    proc.kill()
            uci.set()
            ready.set()

    def cancel(self):
        """Complete the old search before a stopped acknowledgement or new go."""
        with self.lock:
            job = self.current
            if job is None:
                return
            job.cancelled = True
            if not job.done.is_set():
                try:
                    self._send("stop")
                except OSError:
                    self.stop()
                    return
                if not job.done.wait(1):
                    self.stop()
            self.current = None

    def _launch(self, rid, fen, movetime_ms, depth, *, prediction=None, bounded=True,
                search_moves=None, update=None, complete=None, root=None, moves=None):
        if not valid_position(fen):
            return error(rid, "invalid position")
        if type(movetime_ms) is not int or not 0 <= movetime_ms <= MAX_MOVETIME:
            return error(rid, "invalid movetimeMs")
        if type(depth) is not int or not 0 <= depth <= MAX_DEPTH:
            return error(rid, "invalid depth")
        if search_moves is not None and not (
                isinstance(search_moves, list) and 0 < len(search_moves) <= 256 and
                all(valid_move(m) for m in search_moves) and len(set(search_moves)) == len(search_moves)):
            return error(rid, "invalid searchMoves")
        if prediction is not None and not valid_move(prediction):
            return error(rid, "invalid ponderMove")
        position = position_command(fen, root, moves)
        if position is None:
            return error(rid, "invalid position history")
        use_mt = movetime_ms or self.movetime_ms
        use_d = depth or (0 if movetime_ms else self.depth)
        go = "go" if bounded else "go ponder"
        go += f" depth {use_d}" if use_d else f" movetime {use_mt}"
        if search_moves:
            go += " searchmoves " + " ".join(search_moves)
        budget = 180 if use_d or not bounded else use_mt / 1000 + 10
        with self.lock:
            self.cancel()
            if self.proc is None or self.proc.poll() is not None:
                self.start()
            job = self.current = Search(rid, prediction is not None, budget, update, complete)
            try:
                if prediction is not None:
                    self.ponder_event = job.done
                    position += (" " if moves else " moves ") + prediction
                self._send(position)
                if moves or prediction is not None:
                    self._send("d")
                self._send(go)
            except (OSError, ValueError):
                self.stop()
                return error(rid, "engine write failed")
            return job

    def analyse(self, req_id, fen, movetime_ms=0, depth=0, disconnected=None, search_moves=None,
                complete=None, root=None, moves=None):
        job = self._launch(req_id, fen, movetime_ms, depth, search_moves=search_moves, complete=complete,
                           root=root, moves=moves)
        if isinstance(job, dict):
            return job
        if complete:
            return None
        # Local self-test and callers using the synchronous Python API.
        while not job.done.is_set():
            remaining = job.deadline - time.monotonic()
            if remaining <= 0 or disconnected and disconnected():
                with self.lock:
                    if job is self.current:
                        self.cancel()
                return error(req_id, "search interrupted")
            job.done.wait(min(remaining, 0.2) if disconnected else remaining)
        return job.result or error(req_id, "cancelled")

    def ponder(self, req_id, fen, ponder_move, movetime_ms=0, depth=0, on_update=None,
               bounded=False, complete=None, root=None, moves=None):
        if not valid_move(ponder_move):
            return error(req_id, "invalid ponderMove")
        job = self._launch(req_id, fen, movetime_ms, depth, prediction=ponder_move, bounded=bounded,
                           update=on_update, complete=complete, root=root, moves=moves)
        return job if isinstance(job, dict) else None

    def ponderhit(self, req_id):
        with self.lock:
            job = self.current
            if not job or not job.ponder or job.complete is not None:
                return error(req_id, "not pondering")
            if not job.done.is_set():
                self._send("stop")
                if not job.done.wait(2):
                    self.stop()
                    return error(req_id, "ponder timeout")
            self.current = None
            return job.result or error(req_id, "ponder cancelled")


def request_frames(conn, engine):
    """Bound both the size and time of incomplete lines. Keep split UTF-8 bytes intact."""
    buf = bytearray()
    deadline = time.monotonic() + 15
    while True:
        job = engine.current
        wait_until = min(deadline, job.deadline) if job and not job.done.is_set() else deadline
        remaining = wait_until - time.monotonic()
        if remaining <= 0 or not select.select([conn], [], [], remaining)[0]:
            # A completed job no longer constrains this connection's idle timeout.
            if job and job.done.is_set() and wait_until < deadline:
                continue
            raise TimeoutError("session or search timed out")
        data = conn.recv(4096)
        if not data:
            return
        if not buf:
            deadline = time.monotonic() + 10
        buf.extend(data)
        while True:
            end = buf.find(b"\n")
            if end < 0:
                if len(buf) > MAX_FRAME:
                    raise ValueError("request too large")
                break
            if end > MAX_FRAME:
                raise ValueError("request too large")
            line = bytes(buf[:end])
            del buf[:end + 1]
            if not line.strip():
                continue
            yield line
            deadline = time.monotonic() + (10 if buf else 600)


def handle_conn(conn, addr, engine):
    log(f"phone connected: {addr[0]}:{addr[1]}")
    send_lock = threading.Lock()

    def respond(obj):
        line = (json.dumps(obj, separators=(",", ":")) + "\n").encode("utf-8")
        with send_lock:
            conn.sendall(line)

    try:
        conn.settimeout(3)
        if conn.family in (socket.AF_INET, socket.AF_INET6):
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        for line in request_frames(conn, engine):
            try:
                obj = json.loads(line.decode("utf-8"))
                if not isinstance(obj, dict) or type(obj.get("id", -1)) is not int:
                    raise ValueError("invalid command")
            except (ValueError, RecursionError):
                respond(error(-1, "invalid JSON request"))
                continue
            kind, rid = obj.get("t"), obj.get("id", -1)
            if kind == "analyse":
                result = engine.analyse(rid, obj.get("fen"), obj.get("movetimeMs", 0),
                                        obj.get("depth", 0), search_moves=obj.get("searchMoves"),
                                        complete=respond, root=obj.get("historyFen"), moves=obj.get("historyMoves"))
            elif kind == "ponder":
                bounded = obj.get("bounded") is True
                result = engine.ponder(
                    rid, obj.get("fen"), obj.get("ponderMove"),
                    obj.get("movetimeMs", 0), obj.get("depth", 0),
                    on_update=respond, bounded=bounded,
                    complete=respond if bounded and obj.get("autoResult") is True else None,
                    root=obj.get("historyFen"), moves=obj.get("historyMoves"),
                )
            elif kind == "ponderhit":
                result = engine.ponderhit(rid)
            elif kind == "stop":
                engine.cancel()
                result = {"t": "stopped", "id": rid}
            elif kind == "ping":
                result = {"t": "pong"}
            elif kind == "info":
                if engine.proc is None:
                    engine.start()
                result = {"t": "info", "protocol": 2, "name": engine.engine_name,
                          "threads": engine.threads, "hash": engine.hash_mb,
                          "movetime": engine.movetime_ms, "depth": engine.depth}
            else:
                result = error(rid, "unknown command")
            if result is not None:
                respond(result)
    except (OSError, ValueError, RuntimeError) as exc:
        log(f"connection ended: {exc}")
    finally:
        conn.close()
        engine.stop()


def default_hash():
    """Respect small PCs and leave headroom for the OS and a second client."""
    try:
        if os.name == "nt":
            import ctypes
            status = (ctypes.c_ulonglong * 8)()
            status[0] = ctypes.sizeof(status)
            if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(status)):
                return 512
            total_mb = status[1] // (1024 * 1024)
        else:
            total_mb = os.sysconf("SC_PHYS_PAGES") * os.sysconf("SC_PAGE_SIZE") // (1024 * 1024)
    except (OSError, ValueError, AttributeError):
        return 512
    return max(64, min(2048, total_mb // 8))


def serve(listener, args, binary):
    active = {}
    guard = threading.Lock()

    def work(conn, addr):
        try:
            engine = Engine(binary, args.threads, args.hash, args.movetime, args.depth)
            handle_conn(conn, addr, engine)
        finally:
            conn.close()
            with guard:
                active.pop(conn, None)

    try:
        while True:
            conn, addr = listener.accept()
            if args.allow_client and addr[0] not in args.allow_client:
                conn.close()
                continue
            with guard:
                if len(active) >= args.max_clients:
                    conn.close()
                    continue
                worker = threading.Thread(target=work, args=(conn, addr), daemon=True)
                active[conn] = worker
                worker.start()
    except KeyboardInterrupt:
        log("shutting down...")
    finally:
        with guard:
            workers = list(active.items())
        for conn, _ in workers:
            try:
                conn.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        for _, worker in workers:
            worker.join(timeout=4)


def main():
    ap = argparse.ArgumentParser(description="ChessPilot-PC desktop engine")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=41718)
    ap.add_argument("--engine", help="stockfish binary path")
    ap.add_argument("--threads", type=int, default=min(16, max(1, (os.cpu_count() or 4) - 2)))
    ap.add_argument("--hash", type=int, default=default_hash(), help="MB per engine")
    ap.add_argument("--movetime", type=int, default=3000, help="default ms per move")
    ap.add_argument("--depth", type=int, default=0, help="default fixed depth (0 = time-based)")
    ap.add_argument("--max-clients", type=int, default=2, help="maximum concurrent connections")
    ap.add_argument("--allow-client", action="append", help="allow only this phone IPv4 address (repeatable)")
    ap.add_argument("--selftest", action="store_true", help="startpos smoke test, then exit")
    args = ap.parse_args()
    for name, low, high in (("threads", 1, 512), ("hash", 1, 1048576), ("movetime", 1, MAX_MOVETIME),
                            ("depth", 0, MAX_DEPTH), ("port", 1, 65535), ("max_clients", 1, 32)):
        if not low <= getattr(args, name) <= high:
            ap.error(f"{name} must be in {low}..{high}")
    binary = ensure_engine(args.engine)
    if args.selftest:
        engine = Engine(binary, args.threads, args.hash, args.movetime, args.depth)
        try:
            start = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
            res = engine.analyse(1, start, min(args.movetime, 1000))
            print(json.dumps(res))
            return 0 if res.get("t") == "result" else 1
        finally:
            engine.stop()
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            listener.bind((args.host, args.port))
        except OSError as exc:
            sys.exit(f"bind {args.host}:{args.port} failed: {exc}")
        listener.listen(args.max_clients)
        log(f"listening on {args.host}:{args.port} (trusted LAN only, max {args.max_clients} clients)")
        log(f"per client: {args.threads} threads, {args.hash} MB hash. Ctrl+C to stop.")
        serve(listener, args, binary)
    return 0


if __name__ == "__main__":
    sys.exit(main())
