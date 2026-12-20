import com.chessassist.engine.CheckedPosition;
import com.chessassist.engine.GameHistory;
import com.chessassist.engine.PonderSession;
import com.chessassist.engine.PositionRules;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** Compare the app's compiled rules and incremental history with python-chess. */
public final class RulesCheck {
    private static void check(boolean valid, String label, String[] row) {
        if (!valid) throw new AssertionError(label + " in game " + row[0] + ", ply " + row[1] + ", " + row[3]);
    }

    public static void main(String[] args) throws Exception {
        GameHistory tracker = new GameHistory();
        List<String> moves = new ArrayList<>();
        List<String> recent = new ArrayList<>();
        CheckedPosition previous = null;
        int positions = 0;
        try (var input = Files.newBufferedReader(Path.of(args[0]))) {
            String line;
            while ((line = input.readLine()) != null) {
                String[] row = line.split("\t", -1);
                String fen = row[3];
                if (row[1].equals("0")) {
                    tracker = new GameHistory();
                    previous = null;
                    moves.clear();
                    recent.clear();
                } else {
                    String after = previous.after(row[2]);
                    check(after != null && PonderSession.Companion.samePosition$app(after, fen), "Transition", row);
                    moves.add(row[2]);
                }
                var board = PositionRules.INSTANCE.load(fen);
                check(board != null, "FEN rejected", row);
                var current = new CheckedPosition(fen, board);
                String legal = String.join(" ", new TreeSet<>(current.getLegal().keySet()));
                check(row[4].equals(legal), "Legal moves", row);

                // Half of the games supply only the board, as some lessons do.
                boolean historyAvailable = Integer.parseInt(row[0]) % 4 < 2;
                var played = tracker.record(current, historyAvailable ? moves : List.of(), recent);
                int suffix = board.getHalfMoveCounter();
                check(suffix == 0 ? played == null : played != null &&
                        played.getMoves().equals(moves.subList(moves.size() - suffix, moves.size())),
                        "Reversible history", row);
                int repeats = 1 + (board.isRepetition(2) ? 1 : 0) + (board.isRepetition(3) ? 1 : 0);
                check(repeats == Integer.parseInt(row[6]), "Repetition count", row);
                var end = current.automaticEnd("w");
                check(row[5].equals(end == null ? "-" : end.getReason()), "Automatic game end", row);
                previous = current;
                recent.add(fen);
                if (recent.size() > 150) recent.remove(0);
                positions++;
            }
        }
        if (positions == 0) throw new AssertionError("The reference file is empty");
        System.out.println("Verified " + positions + " positions");
    }
}
