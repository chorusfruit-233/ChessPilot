# Duolingo Chess — Reverse-Engineering Map

## Runtime mapping for 6.105.2, 6.106.3 and 6.107.4

ChessPilot selects the bundled profiles by the base APK's DEX fingerprint.
For a different fingerprint, `DexRemapper` uses DexKit 2.3.0 on the installed APK.
It scans the string markers in a single batch, identifies chess model classes
from the labels in their `toString()` methods,
then matches the board and session methods by type, signature and references.
It checks the layouts used by the state and result readers before installing
the hooks. The control screen reports the installed version and any failure.

| Interface | 6.105.2 (2497) | 6.106.3 (2501) | 6.107.4 (2510) |
|---|---|---|---|
| Board setup and live state | `mz6.O(nx5)` and `mz6.J()` | `qe7.P(ca6)` and `qe7.J()` | `ze7.P(r86)` and `ze7.J()` |
| Full FEN and UCI move | `dm5.b()` and `gf6.b()` | `xx5.c()` and `kt6.d()` | `mw5.c()` and `ps6.d()` |
| Committed board state and king status | `qx5.o(o2i)` and `ox5.f()` | `a82.r(k1i)` and `da6.h()` | `v86.q(q9i)` and `s86.h()` |
| PvP result | `tr6.G(ar6, pq8)` | `o67.G(t57, l89)` | `p67.E(u57, ea9)` |
| Assigned color | Bot `j.e0`, PvP `tr6.L` | Bot `j.d0`, PvP `o67.L` | Bot `j.e0`, PvP `p67.K` |
| Mini match start and result | `k25.j(bd6)` and `k25.m(…)` | `bd5.j(zq6)` and `bd5.m(…)` | `tb5.j(aq6)` and `tb5.m(…)` |
| Mini session finish and clock | `le6.F()` reads `le6.z` | `ms6.F()` reads `ms6.z` | `pr6.D()` reads `pr6.y` |
| Promotion preview, choice and reset | `mz6.P(gf6, boolean)`, `mz6.N(Integer, Integer, Integer)`, `mz6.d0()` | `qe7.Q(kt6, boolean)`, `qe7.N(Integer, Integer, Integer)`, `qe7.g0()` | `ze7.Q(ps6, boolean)`, `ze7.N(Integer, Integer, Integer)`, `ze7.g0()` |

The bundled profiles in `module/src/main/assets/dex-profiles.json` were obtained
by running the Kotlin resolver through DexKit's desktop JNI library on the
actual base APKs. Each profile records the base APK SHA-256. The fingerprint
is SHA-256 over the DEX entries sorted by name, with one UTF-8 line containing
name, uncompressed size and CRC32 for each entry.

Only the matching built-in JSON is decoded. For an unfamiliar fingerprint the
first successful scan stores a single bounded descriptor record in the target
process's private code cache. Its checksum includes the DEX fingerprint and
a revision derived from the mapping sources and built-in profiles. The current
class loader resolves the profile before any hook is installed. A failed cache
check or an unresolved cached member triggers a fresh scan in the same call.

Run the following command with a supported private base APK on a test device.
The probe runs the packaged resolver in three separate ART processes. It tests
the built-in profile, a synthetic unknown fingerprint made by adding a probe
DEX, and the cached result without a supplied native library. It checks each
profile against the stored reference. It does not install the target APK.

```bash
python3 tools/verify_android_remap.py app/build/outputs/apk/release/app-release-unsigned.apk /path/to/base.apk
```

Use `--serial` to select a device. An x86_64 emulator also needs
`--dexkit-aar /path/to/dexkit-2.3.0.aar` for its own ABI.

The session controller getter associates the assigned color with its live board.
The bridge sends that assignment to the engine for turn checks. Rive uses the
live chess state's view orientation to convert squares to touch coordinates.

DexKit identifies the mini session finish handler together with the clock field
it reads. The 6.107.4 handler reads `pr6.y`, whose type `iq6` stores the countdown
in `j`. The profile carries the full clock field descriptor.

After the current controller's game use case commits a state, ChessPilot reads
the live board and checks `KingColorAndSpecialState` once per FEN. A `CHECKMATE`
for the side to move ends the game and cancels queued taps before the bot match's
result callback arrives. Tap dispatch also checks the current live FEN.

The promotion profile is optional. DexKit identifies the choice callback via
`ChessPieceType.getRiveValue()` and `ChessHaptic.PROMOTED_PAWN`, the preview via
the destination handler, and the reset via the native `PROMOTION_EVENT` handler.
The choice callback reads the selected pawn's legal moves in `ox5.h`, `da6.h` or `s86.h`.
It takes the one-based Rive row, column and piece value. After the live FEN and
preview match, ChessPilot obtains the selected pawn's ID from the native board.
On the legacy Rive layout, the pawn's nested `promote_trigger_q/r/b/n` input
runs the menu transition and emits `promoted_event`. On the data-bound layout,
the renderer's piece map identifies the pawn in `pieces`. Once its menu is
open, ChessPilot applies the native choice and reset, then sends
`complete_promotion_db_trig` to that pawn's view model. The board also owns
`promoting_column_db_num`. Resetting it to zero releases input after a choice.
Android Rive returns cached property values through `getValue()`. The picker
uses the runtime's locked property poll where available, checks the active column
again, and releases only the original popup even when an input reset fails.
The move history retains the full promotion suffix.

### Exercise the native promotion menu

Use a disposable x86_64 emulator with Android 9 or later, JDK 21, Python 3.11+
and the [Android build tools](../README.md). Supply the reviewed 6.107.4 base
APK and the [Rive Android 11.16.3 AAR](https://repo.maven.apache.org/maven2/app/rive/rive-android/11.16.3/rive-android-11.16.3.aar)
as local files. The probe checks both SHA-256 digests before loading classes.
Always use your own trusted ChessPilot build.

```bash
python3 tools/verify_android_promotion.py \
  app/build/outputs/apk/release/app-release-unsigned.apk \
  /path/to/base.apk /path/to/rive-android-11.16.3.aar --serial emulator-5554
```

The probe uses the APK's actual profile, piece values and menu callback. Its
view accessors wrap the native artboard and state machine. It checks both
perspectives, all eight files and all four promotion pieces. Each trial also
presses and releases the next pawn through the state machine. The probe runs
in a separate ART process, cleans up its temporary files and needs no framework.
Real host callbacks, screen coordinates and cross-process timing still need a
live gameplay test.

## Earlier reference APK: 6.105.2 / versionCode 2497

Source: the fork's draft release asset `_6.105.2.apks` (base + arm64_v8a +
xxxhdpi). Bundle SHA-256:
`cfd396e2b50c91ac050bfe3e9e37bd88632171936f84f96be545f2dca39e7c51`.
The following interfaces were checked against its DEX definitions. This is static
verification plus a module build, not a device/LSPosed gameplay test.

| Role | 6.105.2 class | Evidence |
|---|---|---|
| Game state | `ox5` | `ChessGameState(fen=` |
| FEN | `dm5` | `ChessFen(piecePlacementString=` |
| Board | `x05` | `ChessBoardState(board=` |
| Square | `h55` | `ChessCoordinate(row=`, constructor `(int row, int col)` |
| Move | `gf6` | `ChessMove(from=`, `b()` returns UCI |
| Piece | `eh6` | third parameter of the ShowArrow constructor |
| Setup | `nx5` | `ChessGameSetupModel(fenNotation=` |
| Controller | `mz6` | state getters + exact six-argument arrow method |
| Rive point | `vbz` | `RiveCoordinate(x=` |
| Arrow coordinates | `d9z` | `RiveArrowCoordinates(start=` |
| Arrow event | `jaz` | `ShowArrow(arrowType=` |
| Hide-moves event | `u9z` | `HideValidMoves(gameState=`; historical key `boardUpdateEvent` |
| Resync | `cr6` | `ResyncGameState(fen=` |

`ox5.a/d/e/f` still hold FEN / user color / current player / move history.
`dm5.a..i` still hold placement, active color, four castling rights, en passant,
halfmove clock and fullmove number; `dm5.b()` assembles the full FEN. Thus
`StateBridge` can retain its field accessors. `gf6.b()` remains the UCI getter.
The generator now validates these field types and method signatures before
writing a table, so a future layout change requires a runtime update as well.

The controller changed more substantially:

```kotlin
mz6.I(): ox5  // displayed state, including move-history navigation
mz6.J(): ox5  // live state, read from the game use case's StateFlow
mz6.e0(from: h55, to: h55, animate: Boolean, type: ArrowType, mode: Int, color: ArrowColor)
mz6.c0()      // dispatches the ResetArrows singleton aaz.a via F(...)
mz6.H(row: Int, col: Int): h55  // 1-based; white subtracts 1, black uses 8-index
```

`MainHook` hooks the mapped live state getter and `ArrowPainter` discovers the
exact draw signature. Arrow clearing must
use the generated `methods.clearArrows` mapping: the old hard-coded `r()` is now
an unrelated four-argument method. Arrow generation still rotates both square
indices by `7-index` for Black; automatic taps retain the same orientation.
The controller no longer owns the Rive View directly; constructor hooks on the
kept `app.rive.runtime.kotlin.RiveAnimationView` remain the view discovery path.

For game lifecycle detection, the module reads the live getter `mz6.J()` and
observes `mz6.O(nx5)` board setup. The setup hook publishes the opening with
the new game ID. If the getter is unavailable, it can use the constructed
`ox5` whose setup matches `nx5`, or the setup's starting FEN and move history.
PvP resync uses the same setup method, so the same controller keeps its result.
`k25.j(bd6)` supplies a new mini match ID and can rearm play on the same controller.

| Live handler | Result data |
|---|---|
| `com.duolingo.feature.chess.match.j.I(...)` | Bot result in argument 1, server and client end conditions in arguments 4/5. Kotlin default-mask bits 8/16 mark omitted conditions. |
| `com.duolingo.feature.chess.match.j.N(...)` | Bot timeout, resignation, or abandonment from the client end condition. |
| `tr6.G(ar6, pq8)` | Accepted PvP game-end event, including winning color and end condition in `ar6.a/b`. |
| `k25.m(...)`, `le6.F()` | Mini match result and its end condition, with the session clock as a fallback when the session finishes before a round result. |
| `r37.onCleared()` | The active board's session was closed. |

The session's `r37.l()` returns its board controller. End events are applied
only to the current controller. The loopback snapshot includes the game ID
and optional result, so reconnects replay the result even if the FEN stayed
the same. The remap generator validates the handler signatures and fields
against the APK before writing the mapping.

Regenerate and verify with the same bundle:

```sh
python -m pip install androguard==3.3.5
python tools/remap.py --apk /path/to/_6.105.2.apks
python tools/remap.py --apk /path/to/_6.105.2.apks --check
python -m unittest discover -s tools -v
sh gradlew.sh :app:assembleRelease :app:lintRelease :module:testDebugUnitTest
```

The old script counted Androguard's descriptor spaces as parameter types, so it
missed the controller/square signature, and passed `BytesIO` to `APK` without
`raw=True`, so version extraction failed. Both are fixed. Unresolved or ambiguous
interfaces now stop generation before writing; stale R8 names are not retained.
The unified build uses Gradle 9.4.1 / AGP 9.2.1 / compileSdk 37 and the official
libxposed API 102 (compile-only). `module` is an Android library packaged inside
the `com.chessassist` APK. Target-object reflection no longer uses legacy Xposed
helpers. See [API102_CPU.md](API102_CPU.md) for lifecycle and CPU dispatch details.

## Historical device findings: 6.85.7

All findings below were extracted from the provided APK (`多邻国_6.85.7.apks` → `base.apk`,
`split_config.arm64_v8a.apk`) by mining dex strings and running Androguard over
`classes6.dex`. The app ships R8-minified, so Kotlin data classes keep their property
names only in `toString()`, and their class names are short obfuscated identifiers.

## 1. What the chess course actually is

- **Not Unity.** `libil2cpp.so` / `global-metadata.dat` contain **zero** chess symbols.
  (They belong to a small embedded Unity ad/game component.)
- **Not a WebView game.** The board is a **Rive animation** rendered by
  `app.rive.runtime.kotlin.RiveAnimationView` (`librive-android.so`), driven from Kotlin.
- The chess course logic is **pure Kotlin inside the main APK**, in these packages:
  - `com.duolingo.chess.*` (feature/UI layer, keeps its name!)
  - `com.duolingo.data.chess.*` (domain + network layer, keeps its name!)
  - `com.duolingo.core.chess.*` (lesson/session models, keeps its name!)
  - everything else (engine, board, move models) got R8-renamed to `xx4`-style names.

- Lessons are JSON sessions: `assets/hardcoded_sessions/chess/chess_*.json`
  (`chess_castling`, `chess_normal_check`, `chess_promotion`, `chess_star_rook`).
  They contain `correctMoves` in **`c3e3` coordinate format**, plus
  `moveEvaluationsForPositions` keyed by FEN prefix like
  `4k3/2pp4/8/8/2P5/1KR5/8/8 w` with `wdl` scores — Duolingo grades moves with an
  engine **server-side** (`EvaluateMoveResponse`). No engine is embedded in the app
  (`stockfish` appears nowhere in any dex), so local Stockfish is genuinely additive.

## 2. Obfuscated-name resolution table

Resolution method: the Kotlin data-class `toString()` implementations are
`ChessGameState(fen=...`, `ChessFen(piecePlacementString=...`, etc. We located these
`const-string`s in `toString()` bodies of minified classes:

| Obfuscated | Original (from `toString()`) | Role |
|---|---|---|
| `wq4` | `ChessGameState` | The live game state. **Primary hook target.** |
| `qh4` | `ChessFen` | FEN container. Fields = FEN parts. |
| `vq4` | `ChessGameSetupModel` | Initial position (`fenNotation`) + config. |
| `se5` | `ResyncGameState` | Server resync message. |
| `m9s` | `RiveArrowCoordinates` | `start`/`end` pixel-ish (Dp) coords of an arrow. |
| `q45` | `ChessBulletMiniMatchModel` | Bullet minigame, has `fen`. |
| — | `GameStateInfoForPreviousMove(fen=` | string exists; class renamed; search at runtime |

## 3. The core model classes (fields are Kotlin properties, R8-minified)

### `wq4` = ChessGameState — THE hook target

```kotlin
// wq4 (ChessGameState) — constructed via copy-style static 'a(...)'
class ChessGameState {
  val a: qh4                       // fen: ChessFen
  val b: uc4                       // board: Board (piece lookup)
  val c: vq4                       // setup: ChessGameSetupModel
  val d: ChessPlayerColor          // userColor
  val e: ChessPlayerColor          // turnColor (colorToMove)
  val f: List<o65>                 // moves: history of Move
  val g: ge4                       // (selected/last square holder; see ge4)
  val h: List<...>                 // highlight list
  val i: List<...>                 // legal-move / indicator list
  fun e(): List<o65>               // legal moves for current position
  fun f(String): o65               // find move by uci string ("c3e3")
  fun g(color: ChessPlayerColor): Boolean   // e.g. isInCheck(color)
  fun h(color: ChessPlayerColor): Boolean   // e.g. isCheckmated(color)
  fun c(square: ge4): List<o65>    // legal moves from a square
  // static 'a(...)' = copy(...) with 9 args (fen, board, color, moves, square, lists, int)
}
```

### `qh4` = ChessFen — FEN parts (9-arg ctor + copy)

```kotlin
class ChessFen {
  val a: String            // piecePlacementString  e.g. "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"
  val b: ChessPlayerColor  // turn
  val c: Boolean           // whiteKingsideCastle (castling right)
  val d: Boolean           // whiteQueensideCastle
  val e: Boolean           // blackKingsideCastle
  val f: Boolean           // blackQueensideCastle
  val g: String            // enPassantTarget ("" or "e3" etc.)
  val h: Int               // halfmoveClock
  val i: Int               // fullmoveNumber
  val j: String            // (extra field, e.g. cached full fen)
  fun b(): String          // probably full FEN string
}
```

> **FEN assembly:** `a + " " + b.symbol + " " + castlingString(c,d,e,f) + " " +
> (g ifPresent else "-") + " " + h + " " + i`. The castling string order is KQkq;
> `ChessPlayerColor.getSymbol()` returns `"w"`/`"b"`.

### Board & squares

```kotlin
// ge4 = Square  (CONFIRMED by disassembly of ge4.a() and zi3.U())
class Square {
  val a: Int   // row, 0-based FROM RANK 1 (white side): a=0 → rank 1, a=7 → rank 8
  val b: Int   // column, 0-based: b=0 → 'a'
  fun a(): String  // square name: ('a'+b) + (a+1)  → ge4(4,4).a() == "e5"
}

// zi3 = Square companion helpers (obfuscated)
zi3.U(row: Int, col: Int): Square      // interning factory; ge4(row, col)
zi3.P("e2"): Square                    // parse from 2-char coordinate string

// Board-side helpers on cl5 (CONFIRMED by disassembly):
//   cl5.f(col: Int, row: Int): Square   tap→square, indices are 1..8:
//       WHITE: U(col-1, row-1)          → tap(1,1)=a1, tap(2,5)=e2, tap(1,5)=e1
//       BLACK: U(8-col, 8-row)          → board is ROTATED 180° (a1 at top-right)
//   cl5.i(sq): Square                   flip a square for the current player's display
//   cl5.u(sq): String                   display name adjusted for flip
```

**Screen mapping for auto-play (derived from the above):**
```
white: screen(col=file, rowFromTop=7-(rank-1))
black: 180° rotation → screen(col=7-file, rowFromTop=rank-1)
```
(`AutoPlayer.squareToScreen` implements exactly this.)

// uc4 = Board
class Board {
  val a: List<...>           // pieces
  val b: Map<ge4, Ly65>      // pieceAt map
  fun a(Square, ChessPlayerColor, o65): List<o65>   // legalMovesFrom/similar
  fun b(ChessPlayerColor): ge4                      // kingSquare(color)
  fun c(ge4): Ly65           // pieceAt(square)
  fun d(ChessPlayerColor): Boolean                  // e.g. canCastle / inCheck
}

// Ly65 = Piece
class Piece {
  val a: String        // id (uuid-ish)
  val b: ChessPieceType  // PAWN..KING (com/duolingo/chess/model/ChessPieceType)
  val c: ChessPlayerColor
  val d: Boolean       // hasMoved
}

// Lo65 = Move
class Move {
  val a: ge4                    // from
  val b: ge4                    // to
  val c: ChessPieceType         // pieceType
  val d: ChessPlayerColor       // color
  val e: ge4                    // capturedAt (nullable)
  val f: Ly65                   // promotion piece? (nullable)
  val g: x65                    // annotation/eval enum (nullable)
  val h: Boolean                // isCastle? / isCheck?
  val i: Boolean
  fun b(): String               // uci coordinate string "c3e3"
}
```

### Rive board controller — `cl5` (all drawing + interaction)

```kotlin
class cl5 {                        // = ChessRiveBoardController (drives RiveAnimationView)
  val e: nh3                       // callback wrapper (RiveWrapperView2$CallbackRiveAnimationView)
  val f: we7                       // rive view model holder
  val g: wq4                       // current ChessGameState (updated on every render)
  val a: q42                       // rive view / binding
  val b: kc4                       // config booleans (9 flags: touch enabled, shows coords...)
  // ---- drawing ----
  fun s(from: ge4, to: ge4, animate: Boolean, type: ArrowType, mode: Int, color: ArrowColor)
      // draws an arrow on the board (this is what CheckmateHelper hint uses)
  fun j(sq: ge4, sq2: ge4, highlight: SquareHighlightType)  // highlight squares
  fun l(sq: ge4, on: Boolean)      // select/deselect square
  fun n(); fun o(); fun v(); fun r()  // clear/reset variants (ResetArrows, ResetPreviousMoveHighlights)
  // ---- state ----
  fun g(): wq4                     // current ChessGameState
  fun k(setup: vq4)                // start new game from ChessGameSetupModel
  fun f(col: Int, row: Int): ge4   // tap (col,row) -> Square  ← coordinate mapping for auto-play
  fun i(sq: ge4): ge4              // transform square (board flip)
  fun u(sq: ge4): String           // square name
  fun h(move: o65): List<...>      // squares crossed by move
  fun m(from: ge4, state: wq4, b: Boolean)  // on-tap handler core (piece selection)
}
```

### Hint-arrow model — `kas` (what CheckmateHelper builds, and what we build too)

```kotlin
class kas {                // = ChessRiveArrow (Dr). RiveUiState holds a List of these
  val a: ArrowType         // SOLID / DOTTED
  val b: String            // arrow id
  val c: Ly65              // piece being moved (nullable)
  val d: m9s               // coordinates (start/end as xbs = Dp point)
  val e: ArrowColor        // GRAY / RED / YELLOW
}

class m9s {                // = RiveArrowCoordinates
  val a: xbs               // start: (Double x, Double y)
  val b: xbs               // end
}
class xbs { val a: Double; val b: Double }   // = Point (Dp)
```

`x9s(ChessGameState)` is a data-holder class wrapping a fresh state (`x9s(wq4)`) —
likely the "board update" event; hook its constructor to observe every state change.

### Checkmate-helper (server hint) — proof the in-app arrow channel works

```kotlin
// com/duolingo/data/chess/match/domain/CheckmateHelperModel (kept name)
// fields: suggestedMoveArrow: kas, suggestionScores: Map, suggestionReason, ...
// com/duolingo/data/chess/match/network/response/CheckmateHelperConfig (kept name)
```
The Rive UI state class(es) (`ac4`, `cc4` in classes6.dex) carry
`suggestedMoveArrow`, `substeps`, etc. — hooking `cl5.s(...)` is equivalent and simpler.

### Matches / lesson layer (kept names, useful for context)

```
com/duolingo/chess/match/ChessMatchActivity + ChessMatchActivityViewModel
com/duolingo/feature/chess/match/ChessMatchSessionFragment + ChessMatchSessionViewModel
com/duolingo/feature/chess/minimatch/ChessMiniMatchViewModel / ChessMiniMatchSessionViewModel
com/duolingo/session/challenges/chess/ChessPuzzleFragment + ChessPuzzleViewModel
com/duolingo/data/chess/match/domain/ChessBotMatch   // fields: status, playerColor, moves(PVector), ...
com/duolingo/data/chess/match/domain/ChessBotMatchStatus$*  // NotStarted/AwaitingFirstUserMove/FirstMoveReceived/UpdateReceived/CheckMateHelperUpdateReceived/ErrorOrTimeout
com/duolingo/data/chess/domain/ChessMoveCorrectness / com/duolingo/core/chess/MoveCorrectness
com/duolingo/feature/debug/settings/chess/ChessMatchStartingFenDebugSettingsActivity
   // debug screen: "resetChessMatchStartingFenAndColor" + "updateChessMatchStartingFen(String)"
```

### Rive enum ordinals (needed to call `cl5.s(...)`)

```
com/duolingo/chess/model/rive/ArrowType         : SOLID, DOTTED            (getValue(): Int)
com/duolingo/chess/model/rive/ArrowColor        : GRAY, RED, YELLOW        (getValue(): Int)
com/duolingo/chess/model/rive/SquareHighlightType: OFF, GREEN, RED, YELLOW (getValue(): Int)
```

### CONFIRMED: how Duolingo itself draws an arrow (game-review controller `hq4.j`)

```smali
# hq4.j() parses a UCI string (e.g. "e2e4q" — 5th char = promotion piece), then:
from = zi3.P("e2")                 # Square from 2-char coordinate
vto   = zi3.P("e4")
promo = ChessPieceType.Companion.a("q")   # promotion char → type
cl5.s(from, to, /*animate=*/false, ArrowType.SOLID, /*mode=*/0, ArrowColor.YELLOW)
```
The call convention matches `ArrowPainter`. The UCI string carries the promotion
piece type. Interactive promotion uses the native board callbacks described above.

## 4. Hook-point strategy (in order of preference)

1. **`wq4` constructor (any ctor / static `a` copy factory)** → canonical position event.
   From the instance read `b.a` (fen placement string), `d` (user color), `e` (turn).
2. **`qh4` constructor** → raw FEN parts even when the state class changes between
   lesson/match modes (some modes build `ChessFen` directly, e.g. bullet minigame).
3. **`cl5.g()` return** → "board rendered" confirmation + square↔pixel context is in the
   same controller (use `f(col,row)` for auto-play mapping).
4. **`cl5.s(...)` call observation** → learn Duolingo's own arrow format (and, in the
   "draw hint" mode, we simply *call* `s` ourselves on the same controller).
5. **`com/duolingo/feature/chess/match/ChessMatchSessionViewModel`** (kept name,
   Compose state flows) → fallback: mine `StateFlow<ChessBotMatch>` etc. at runtime.

## 5. Auto-play: screen coordinates

- `cl5.f(col: Int, row: Int): ge4` converts a logical tap coordinate to a `Square` —
  the inverse mapping is what we need: get board View bounds from the Rive
  `RiveAnimationView` (attached in `cl5.a`/`e`), divide into 8×8, respect board flip
  (when `d == ChessPlayerColor.BLACK` the board is flipped).
- Injected taps go through the module's own `MotionEvent` dispatch on the main thread
  (`MotionEvent.obtain(...)` → `view.dispatchTouchEvent(...)`) — no root needed since
  we run **inside** the target process via LSPosed. The shell-input fallback exists for
  the non-module companion-only mode.

## 6. Re-mapping for future versions

Run `tools/remap.py --apk <new>.apk`: it re-runs exactly this procedure (string-mines
`ChessGameState(fen=` etc., resolves owner classes, prints the Kotlin side of the table)
and writes `module/src/main/assets/remap.json` which `XposedBridge` loads to resolve
current names at runtime — so the module survives R8 renames across app updates.
