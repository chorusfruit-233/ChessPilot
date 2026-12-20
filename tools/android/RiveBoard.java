import app.rive.runtime.kotlin.core.Artboard;
import app.rive.runtime.kotlin.core.File;
import app.rive.runtime.kotlin.core.RendererType;
import app.rive.runtime.kotlin.core.Rive;
import app.rive.runtime.kotlin.core.StateMachineInstance;
import app.rive.runtime.kotlin.core.ViewModelInstance;
import app.rive.runtime.kotlin.core.ViewModelListProperty;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/** Only the view accessors are simulated. The artboard, state machine, data
 * binding properties and pointer hit tests use the Android Rive runtime. */
public final class RiveBoard {
    private final Artboard board;
    private final StateMachineInstance machine;
    private final ViewModelInstance model;

    public RiveBoard getController() { return this; }
    public Artboard getActiveArtboard() { return board; }
    public List<StateMachineInstance> getStateMachines() { return Collections.singletonList(machine); }

    private RiveBoard(File file) throws Exception {
        board = file.getFirstArtboard();
        machine = board.stateMachine("chess_statemachine");
        model = file.defaultViewModelForArtboard(board).createDefaultInstance();
        machine.setViewModelInstance(model);
    }

    private void advance(int frames) {
        for (int i = 0; i < frames; i++) machine.advance(1f / 60);
        model.pollChanges$kotlin_release();
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private void exercise(boolean black, int file, char suffix, int piece, Consumer<Object[]> select)
            throws Exception {
        int col = black ? 8 - file : file + 1;
        char square = (char) ('a' + file);
        String move = "" + square + (black ? '2' : '7') + square + (black ? '1' : '8') + suffix;
        int index = black ? 17 : 1;
        ViewModelListProperty pieces = model.getListProperty("pieces");
        ViewModelInstance pawn = pieces.get(index);
        ViewModelInstance next = pieces.get(index - 1);
        model.getBooleanProperty("player_white_db_bool").setValue(!black);
        pawn.getNumberProperty("column_db_num").setValue((float) col);
        pawn.getNumberProperty("row_db_num").setValue(8f);
        pawn.getBooleanProperty("visible_db_bool").setValue(true);
        advance(30);
        pawn.getTriggerProperty("promotion_box_db_trig").trigger();
        advance(30);
        check(model.getNumberProperty("promoting_column_db_num").getValue() == col &&
                pawn.getBooleanProperty("promotion_in_progress_db_bool").getValue(), "No popup " + move);

        select.accept(new Object[]{this, black ? "B_P_2" : "W_P_2", move, black, piece});
        advance(50);
        check(model.getNumberProperty("promoting_column_db_num").getValue() == 0f &&
                !pawn.getBooleanProperty("promotion_in_progress_db_bool").getValue(), "Popup stuck " + move);
        check(pawn.getNumberProperty("piece_type_db_num").getValue() == piece, "Wrong piece " + move);

        // The pawn flag alone can clear even while the popup still owns input.
        int y = black ? 125 : 375;
        machine.pointerMove(0, 25, y);
        advance(2);
        machine.pointerDown(0, 25, y);
        advance(3);
        check(next.getBooleanProperty("piece_down_db_bool").getValue() &&
                model.getNumberProperty("active_piece_db_num").getValue() == index, "Next tap blocked " + move);
        machine.pointerUp(0, 25, y);
        advance(4);
        check(!next.getBooleanProperty("piece_down_db_bool").getValue(), "Release blocked " + move);
        System.out.println("Passed " + move + " and next tap");
    }

    public static void run(String directory, Consumer<Object[]> select) throws Exception {
        System.loadLibrary("c++_shared");
        System.loadLibrary("rive-android");
        Rive.initializeCppEnvironment();
        byte[] bytes = Files.readAllBytes(Paths.get(directory, "board.riv"));
        int[] values = {4, 1, 3, 2};
        for (int square = 0; square < 8; square++) {
            File file = new File(bytes, RendererType.Canvas, null);
            try {
                for (int i = 0; i < values.length; i++) {
                    for (boolean black : new boolean[]{false, true}) {
                        new RiveBoard(file).exercise(black, square, "qrbn".charAt(i), values[i], select);
                    }
                }
            } finally {
                file.release();
            }
        }
    }
}
