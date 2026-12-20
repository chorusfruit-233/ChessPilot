#!/usr/bin/env python3
"""Generate a reproducible legal-position oracle using chess==1.11.2."""
import argparse
from collections import Counter
from pathlib import Path
import random
import sys

import chess

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "pc"))
from pc_engine import valid_position


def generate(out, games, seed):
    rng = random.Random(seed)
    counts = Counter()
    for game in range(games):
        board = chess.Board()
        last = "-"
        for ply in range(250):
            legal = list(board.legal_moves)
            result = board.outcome()
            reason = result.termination.name if result else "-"
            reason = {"SEVENTYFIVE_MOVES": "SEVENTY_FIVE_MOVES", "FIVEFOLD_REPETITION": "REPETITION"}.get(
                reason, reason)
            # Writers differ on double pushes with no possible capture.
            fen = board.fen(en_passant="fen" if game % 2 else "legal")
            if not valid_position(fen):
                raise AssertionError(f"PC rejected a legal position in game {game}, ply {ply}: {fen}")
            repeats = 1 + int(board.is_repetition(2)) + int(board.is_repetition(3))
            moves = " ".join(sorted(move.uci() for move in legal))
            print(game, ply, last, fen, moves, reason, repeats, sep="\t", file=out)
            counts["positions"] += 1
            counts["legal"] += len(legal)
            if result:
                counts[reason] += 1
                break

            # Prefer rare special moves. Mix ordinary games with material
            # exchanges to reach a wide range of legal endgames quickly.
            special = [m for m in legal if board.is_en_passant(m) or board.is_castling(m) or m.promotion]
            if special:
                move = rng.choice(special)
            elif game % 3 and rng.random() < .43:
                move = rng.choice([m for m in legal if board.is_capture(m)] or legal)
            else:
                move = rng.choice(legal)
            if board.is_en_passant(move):
                counts["en_passant"] += 1
            if board.is_castling(move):
                counts["castling"] += 1
            if move.promotion:
                counts["promotion"] += 1
            last = move.uci()
            board.push(move)
    print(f"seed={seed} games={games} {dict(counts)}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--games", type=int, default=280)
    parser.add_argument("--seed", type=int, default=20261220)
    args = parser.parse_args()
    if args.games < 1:
        parser.error("--games must be positive")
    with args.output.open("w", encoding="utf-8", newline="\n") as stream:
        generate(stream, args.games, args.seed)
