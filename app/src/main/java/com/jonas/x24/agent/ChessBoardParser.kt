package com.jonas.x24.agent

/**
 * #20 Dedicated Chess Board State Parser (com.chess) + #21 Auto Game-Over Detector.
 * Turns raw Chess accessibility nodes into a crisp FEN + turn indicator + piece summary,
 * drastically cutting wrong-color moves and wasted taps!
 */
object ChessBoardParser {

    data class ChessState(
        val fen: String,
        val turn: String,
        val lastWhiteMove: String,
        val lastBlackMove: String,
        val gameOverReason: String?
    )

    private val squarePieceRegex = Regex(
        "^(White|Black)\\s+(Pawn|Rook|Knight|Bishop|Queen|King)\\s+on\\s+([a-h][1-8])\\b",
        RegexOption.IGNORE_CASE
    )

    private val gameOverKeywords = listOf(
        "checkmate", "you won", "you lost", "stalemate", "draw by",
        "game drawn", "resigned", "timeout", "time out", "game over",
        "aborted", "won by resignation", "won on time"
    )

    fun detectGameOver(snapshot: ScreenSnapshot?): String? {
        if (snapshot == null || snapshot.packageName != "com.chess") return null
        for (el in snapshot.elements) {
            val l = el.label.trim()
            val low = l.lowercase()
            if (l.length in 4..80 && gameOverKeywords.any { low.contains(it) }) {
                // Avoid matching UI buttons like "Resign" or "Draw" during live play
                if (low == "resign" || low == "draw" || low == "offer draw") continue
                return l
            }
        }
        return null
    }

    fun parse(snapshot: ScreenSnapshot?): ChessState? {
        if (snapshot == null || snapshot.packageName != "com.chess") return null
        val board = Array(8) { CharArray(8) { ' ' } }
        var foundPieces = 0
        var lastWhite = ""
        var lastBlack = ""

        for (el in snapshot.elements) {
            val lbl = el.label.trim()
            val m = squarePieceRegex.find(lbl)
            if (m != null) {
                val color = m.groupValues[1].lowercase()
                val piece = m.groupValues[2].lowercase()
                val sq = m.groupValues[3].lowercase()
                val fileIdx = sq[0] - 'a'
                val rankIdx = sq[1] - '1'
                if (fileIdx in 0..7 && rankIdx in 0..7) {
                    val ch = when (piece) {
                        "pawn" -> 'p'
                        "rook" -> 'r'
                        "knight" -> 'n'
                        "bishop" -> 'b'
                        "queen" -> 'q'
                        "king" -> 'k'
                        else -> ' '
                    }
                    board[rankIdx][fileIdx] = if (color == "white") ch.uppercaseChar() else ch
                    foundPieces++
                }
            }
            val vid = el.viewId.orEmpty().lowercase()
            if (vid.contains("whitemovetext") && lbl.isNotBlank()) lastWhite = lbl
            if (vid.contains("blackmovetext") && lbl.isNotBlank()) lastBlack = lbl
        }

        val gameOver = detectGameOver(snapshot)
        if (foundPieces < 2 && gameOver == null) return null

        val fenRows = mutableListOf<String>()
        for (r in 7 downTo 0) {
            var empty = 0
            val sb = StringBuilder()
            for (c in 0..7) {
                val p = board[r][c]
                if (p == ' ') empty++
                else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(p)
                }
            }
            if (empty > 0) sb.append(empty)
            fenRows.add(sb.toString())
        }
        val fenBoard = fenRows.joinToString("/")
        val turn = when {
            lastWhite.isNotBlank() && lastBlack.isBlank() -> "b"
            lastBlack.isNotBlank() && lastWhite.isNotBlank() -> "w"
            else -> "w"
        }
        val fullFen = if (foundPieces >= 2) "$fenBoard $turn - - 0 1" else "(board hidden)"
        return ChessState(fullFen, if (turn == "w") "White" else "Black", lastWhite, lastBlack, gameOver)
    }

    fun formatForPrompt(snapshot: ScreenSnapshot?): String {
        val st = parse(snapshot) ?: return ""
        val sb = StringBuilder("\n[CHESS PARSER]\n")
        sb.append("FEN: ${st.fen}\n")
        sb.append("Est. Turn: ${st.turn}")
        if (st.lastWhiteMove.isNotBlank()) sb.append(" | Last White: ${st.lastWhiteMove}")
        if (st.lastBlackMove.isNotBlank()) sb.append(" | Last Black: ${st.lastBlackMove}")
        if (st.gameOverReason != null) {
            sb.append("\nGAME OVER DETECTED: \"${st.gameOverReason}\" — announce result & call complete_goal!")
        }
        return sb.toString()
    }
}
