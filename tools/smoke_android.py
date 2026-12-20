#!/usr/bin/env python3
"""Exercise the installed app and its own Stockfish with synthetic board positions.

Use a disposable emulator with ChessPilot's service running, local analysis
selected and no Xposed pairing. No Duolingo installation or taps are needed.
"""
import argparse
import json
import socket
import subprocess
import time
import uuid


def position(sock, game, color, fen, moves=""):
    message = {"t": "position", "game": game, "user": color, "turn": fen.split()[1],
               "fen": fen, "moves": moves, "rendered": True}
    sock.sendall(json.dumps(message).encode("utf-8") + b"\n")


def receive(sock, stream, game, kind, fen):
    deadline = time.monotonic() + 180
    while True:
        left = deadline - time.monotonic()
        if left <= 0:
            raise TimeoutError(f"Waiting for {kind} in {game}")
        sock.settimeout(left)
        raw = stream.readline(16385)
        if not raw.endswith(b"\n"):
            raise RuntimeError("Check that this test emulator runs the service without a paired module")
        message = json.loads(raw)
        if message.get("t") not in ("bestmove", "play", "game_end"):
            continue
        if (message.get("t"), message.get("game"), message.get("fen")) != (kind, game, fen):
            raise RuntimeError(f"Stale or unexpected response: {message}")
        return message


def exercise(sock, stream):
    # Either a rook or a queen delivers mate. Check the actual resulting FEN
    # without sending the app an end event or any move history.
    for color, start, promotion, finish in (
        ("w", "7k/P7/6K1/8/8/8/8/8 w - - 0 1", "a7a8", "{}6k/8/6K1/8/8/8/8/8 b - - 0 1"),
        ("b", "8/8/8/8/8/6k1/p7/7K b - - 0 1", "a2a1", "8/8/8/8/8/6k1/8/{}6K w - - 0 2"),
    ):
        game = "smoke-" + uuid.uuid4().hex
        position(sock, game, color, start)
        result = receive(sock, stream, game, "bestmove", start)
        move = result.get("move")
        if move not in (promotion + "q", promotion + "r"):
            raise RuntimeError(f"Expected promotion with mate, got {result}")
        final = finish.format(move[-1].upper() if color == "w" else move[-1])
        position(sock, game, color, final)
        terminal = receive(sock, stream, game, "game_end", final)
        if terminal.get("end") != "CHECKMATE" or terminal.get("outcome") != "WIN":
            raise RuntimeError(f"Incorrect game outcome: {terminal}")
        print(color, move, "CHECKMATE, WIN", flush=True)

    # Four 28-ply knight circuits prove the fifth occurrence of the opening.
    # This also exercises delivery of a line longer than the claimable 50 moves.
    route = "b1a3 a3c4 c4e3 e3g4 g1f3 f3d4 d4b3 g4e3 b3d4 d4f3 e3c4 c4a3 a3b1 f3g1"
    mirror = str.maketrans("12345678", "87654321")
    cycle = [item for move in route.split() for item in (move, move.translate(mirror))]
    opening = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 112 57"
    for reason, fen, moves in (
        ("STALEMATE", "7k/5Q2/6K1/8/8/8/8/8 b - - 4 3", ""),
        ("INSUFFICIENT_MATERIAL", "4k3/8/8/8/8/8/8/2N1K3 b - - 0 1", ""),
        ("SEVENTY_FIVE_MOVES", "4k3/8/8/8/8/8/8/R3K3 w - - 150 90", ""),
        ("REPETITION", opening, " ".join(cycle * 4)),
    ):
        game = "smoke-" + uuid.uuid4().hex
        position(sock, game, fen.split()[1], fen, moves)
        result = receive(sock, stream, game, "game_end", fen)
        if (result.get("end"), result.get("outcome")) != (reason, "DRAW"):
            raise RuntimeError(f"Incorrect game outcome: {result}")
        print(reason, "DRAW", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Disposable Android emulator serial")
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    adb = [args.adb, "-s", args.serial]
    if subprocess.check_output(adb + ["shell", "getprop", "ro.kernel.qemu"], text=True).strip() != "1":
        parser.error("Use a dedicated emulator. This test replaces the connected board.")
    port = int(subprocess.check_output(adb + ["forward", "tcp:0", "tcp:41717"], text=True))
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=15) as sock, sock.makefile("rb") as stream:
            exercise(sock, stream)
    finally:
        subprocess.run(adb + ["forward", "--remove", f"tcp:{port}"], check=True)


if __name__ == "__main__":
    main()
