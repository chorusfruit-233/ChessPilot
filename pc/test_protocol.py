import hashlib
import io
import json
import os
from pathlib import Path
import socket
import tempfile
import threading
import unittest
from unittest.mock import patch
import zipfile

import pc_engine as pc

ENGINE = os.environ.get("STOCKFISH_BIN")
OPENING = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
SOURCE = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
TARGET = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"


class ProtocolTests(unittest.TestCase):
    def test_strict_standard_chess_positions(self):
        for accepted in (OPENING, SOURCE, TARGET, SOURCE.replace(" - ", " e3 "),
                         "7k/6Q1/6K1/8/8/8/8/8 b - - 0 1", "7k/5Q2/6K1/8/8/8/8/8 b - - 3 24"):
            self.assertTrue(pc.valid_position(accepted), accepted)
        for invalid in (None, True, [], OPENING + "\nstop", OPENING + " ", OPENING.replace(" - ", " h3 "),
                        OPENING.replace("8/8", "7/8"), OPENING.replace("KQkq", "QKQK"),
                        OPENING.replace("bq", "qq"), OPENING.replace("0 1", "32768 1"),
                        "7k/6Q1/6K1/8/8/8/8/8 w - - 0 1", "7k/6P1/6K1/8/8/8/8/8 w - - 0 1",
                        "Kk6/8/8/8/8/8/8/8 b - - 0 1", "7k/8/8/8/8/8/8/pK6 b - - 0 1"):
            self.assertFalse(pc.valid_position(invalid), invalid)

    def test_invalid_jobs_never_spawn_engine(self):
        eng = pc.Engine("unavailable", 1, 16, 1000, 0)
        for args in ({"depth": -1}, {"movetime_ms": 999999}, {"depth": True}, {"depth": "5"},
                     {"movetime_ms": 0.5}, {"search_moves": ["e2e4", "e2e4"]}):
            self.assertEqual("error", eng.analyse(5, OPENING, **args)["t"])
        for invalid in (None, [], "f2f2", "a7a9q", "g1f3\nquit"):
            self.assertEqual("error", eng.ponder(5, OPENING, invalid)["t"])
        self.assertIsNone(eng.proc)

    def test_history_is_bounded_and_cannot_add_commands_or_mismatch_counters(self):
        fen = OPENING.replace("0 1", "4 3")
        moves = ["g1f3", "g8f6", "f3g1", "f6g8"]
        self.assertEqual("position fen " + OPENING + " moves " + " ".join(moves),
                         pc.position_command(fen, OPENING, moves))
        for invalid in (moves[:2], [None], "x", moves * 30, moves[:3] + ["f6g8\nquit"]):
            self.assertIsNone(pc.position_command(fen, OPENING, invalid))
        self.assertIsNone(pc.position_command(fen, OPENING + "\nstop", moves))
        self.assertIsNone(pc.position_command(fen.replace("4 3", "4 4"), OPENING, moves))

    def test_verified_suffix_can_continue_after_the_fifty_move_claim(self):
        cycle = ["g1f3", "g8f6", "f3g1", "f6g8"]
        # Check the transport bound independently of the phone's end rules.
        fen = OPENING.replace("0 1", "148 75")
        self.assertIsNotNone(pc.position_command(fen, OPENING, cycle * 37))
        over = OPENING.replace("0 1", "152 77")
        self.assertIsNone(pc.position_command(over, OPENING, cycle * 38))

    def test_only_exact_matching_scores_reach_the_result(self):
        search = pc.Search(5, False, 1, None, None)
        search.consume("info depth 5 score cp 23 nodes 10 nps 1000 time 10 pv a2a3 h7h6")
        search.consume("info depth 6 score cp 100 lowerbound pv a2a3")
        search.consume("info depth 7 currmove b2b3")
        search.consume("bestmove a2a3 ponder h7h6")
        self.assertEqual(23, search.result["scoreCp"])
        self.assertEqual(5, search.result["depth"])
        self.assertEqual(1000, search.result["nps"])
        self.assertEqual(10, search.result["timeMs"])
        other = pc.Search(6, False, 1, None, None)
        other.consume("info depth 9 score mate 2 pv c2c3")
        other.consume("bestmove a2a4")
        self.assertIsNone(other.result["scoreCp"])
        self.assertFalse(other.result["isMate"])

    def test_verified_download_installs_only_the_named_binary(self):
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w") as z:
            z.writestr("stockfish/" + pc.BINARY_NAME, b"test")
            z.writestr("stockfish/other.exe", b"unrelated")
        payload = archive.getvalue()
        with tempfile.TemporaryDirectory() as tmp, patch.object(pc, "ENGINE_DIR", Path(tmp)):
            with patch.object(pc.urllib.request, "urlopen", return_value=io.BytesIO(payload)):
                with self.assertRaisesRegex(ValueError, "SHA-256"):
                    pc.download_engine()
            self.assertEqual([], list(Path(tmp).iterdir()))
            with patch.object(pc.urllib.request, "urlopen", return_value=io.BytesIO(payload)), \
                    patch.object(pc, "SF19_SHA256", hashlib.sha256(payload).hexdigest()):
                binary = pc.download_engine()
            self.assertEqual([binary], list(Path(tmp).iterdir()))
            self.assertEqual(b"test", binary.read_bytes())


@unittest.skipUnless(ENGINE, "set STOCKFISH_BIN to run native tests")
class RemoteStreamTests(unittest.TestCase):
    def setUp(self):
        server, self.phone = socket.socketpair()
        self.phone.settimeout(6)
        self.reader = self.phone.makefile("rb")
        self.engine = pc.Engine(ENGINE, 1, 16, 2000, 40)
        self.worker = threading.Thread(target=pc.handle_conn, args=(server, ("test", 0), self.engine), daemon=True)
        self.worker.start()

    def tearDown(self):
        self.reader.close()
        self.phone.close()
        self.worker.join(4)
        self.assertFalse(self.worker.is_alive())
        self.assertIsNone(self.engine.proc)

    def send(self, **request):
        self.phone.sendall((json.dumps(request) + "\n").encode())

    def receive(self):
        return json.loads(self.reader.readline())

    def test_auto_result_and_legacy_ponder_use_the_same_process(self):
        self.send(t="info")
        self.assertEqual(2, self.receive()["protocol"])
        original = self.engine.proc
        self.send(t="ponder", id=21, fen=SOURCE, ponderMove="e7e5", bounded=True, depth=6, autoResult=True)
        count = 0
        while True:
            reply = self.receive()
            self.assertEqual(21, reply["id"])
            self.assertEqual(TARGET, reply["fen"])
            if reply["t"] == "result":
                break
            self.assertEqual("ponder_info", reply["t"])
            count += 1
        self.assertGreater(count, 0)
        self.assertEqual(6, reply["depth"])
        self.assertIn("nps", reply)
        self.send(t="ponder", id=22, fen=SOURCE, ponderMove="e7e5", bounded=True, depth=6)
        self.assertEqual("ponder_info", self.receive()["t"])
        self.send(t="ponderhit", id=23)
        while True:
            final = self.receive()
            if final["t"] != "ponder_info":
                break
        self.assertEqual("result", final["t"])
        self.assertEqual(22, final["id"])
        self.assertIs(original, self.engine.proc)

    def test_stop_during_analysis_drains_before_the_following_search(self):
        for i in range(6):
            self.send(t="analyse", id=3*i, fen=OPENING, depth=70)
            self.send(t="stop", id=3*i+1)
            self.send(t="analyse", id=3*i+2, fen=SOURCE, depth=4, searchMoves=["g8f6"])
            self.assertEqual({"t": "stopped", "id": 3*i+1}, self.receive())
            result = self.receive()
            self.assertEqual(3*i+2, result["id"])
            self.assertEqual("g8f6", result["uci"])
            self.assertEqual(4, result["depth"])

    def test_explicit_time_overrides_server_depth_and_uses_no_extra_ready_barrier(self):
        seen = []
        send = self.engine._send

        def trace(cmd):
            seen.append(cmd)
            send(cmd)

        self.engine._send = trace
        self.send(t="analyse", id=1, fen=OPENING, movetimeMs=80, depth=0)
        self.assertEqual("result", self.receive()["t"])
        self.assertIn("go movetime 80", seen)
        self.send(t="analyse", id=2, fen=SOURCE, depth=3)
        self.assertEqual(3, self.receive()["depth"])
        self.assertEqual(1, seen.count("isready"))
        self.assertNotIn("stop", seen)

    def test_split_frames_errors_and_size_limit_do_not_start_a_process(self):
        self.phone.sendall(b'{"t":"pi')
        self.phone.sendall(b'ng"}\nnull\n[]\n{\n' + b"x" * (pc.MAX_FRAME + 1))
        self.assertEqual("pong", self.receive()["t"])
        for _ in range(3):
            self.assertEqual("error", self.receive()["t"])
        self.worker.join(2)
        self.assertFalse(self.worker.is_alive())
        self.assertIsNone(self.engine.reader)


if __name__ == "__main__":
    unittest.main()
