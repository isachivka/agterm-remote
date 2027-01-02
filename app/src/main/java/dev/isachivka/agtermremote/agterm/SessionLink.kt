package dev.isachivka.agtermremote.agterm

/**
 * A link that shows one session on one of its panes: `agterm-remote://session/<id>?pane=left`.
 *
 * Any page and any app can open it, so it can name a session and nothing more: a link with anything else in it is no
 * link. A web page writes it as `intent://…#Intent;scheme=agterm-remote;package=…;end`. Chrome unwraps that before the app
 * is asked, and the app's own web view does not.
 */
data class SessionLink(val id: String, val pane: Pane) {
    companion object {
        private const val TARGET = """session/([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})\?pane=(left|right)"""
        private val PLAIN = Regex("agterm-remote://$TARGET")
        private val INTENT = Regex("intent://$TARGET#Intent;scheme=agterm-remote;package=dev\\.isachivka\\.agtermremote;end")

        fun of(url: String?): SessionLink? {
            val (id, pane) = url?.let { PLAIN.matchEntire(it) ?: INTENT.matchEntire(it) }?.destructured ?: return null
            return SessionLink(id, if (pane == "right") Pane.Right else Pane.Left)
        }
    }
}
