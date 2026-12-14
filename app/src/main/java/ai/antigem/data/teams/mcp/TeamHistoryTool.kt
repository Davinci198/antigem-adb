package ai.antigem.data.teams.mcp

import ai.antigem.data.teams.Member
import ai.antigem.data.teams.Place
import ai.antigem.data.teams.TeamChat
import ai.antigem.data.teams.TeamCore
import ai.antigem.data.teams.TeamSession
import ai.antigem.domain.model.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object TeamHistoryTool {
    fun properties() = JSONObject().apply {
        fun field(key: String, description: String, type: String = "string") {
            put(key, JSONObject().put("type", type).put("description", description))
        }
        field("action", "search (default), browse, life or read")
        field("query", "Literal phrase, case insensitive")
        field("chat", "Chat title or chat key from a result. For life, words in the place name.")
        field("from", "First UTC date, YYYY-MM-DD")
        field("to", "Last UTC date, YYYY-MM-DD")
        field("ref", "Result reference for read")
        field("offset", "Continue a long read from the returned character offset", "integer")
        field("cursor", "Continue with the same action and filters")
        field("limit", "Page size 1–10, default 5", "integer")
        field("radius", "Messages on each side of a read result, 0–4, default 2", "integer")
    }

    suspend fun call(sessionId: String, me: Member, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        fun allowed(): Boolean {
            val s = TeamCore.sessionRow(sessionId) ?: return false
            return s.memberId == me.id && !s.archived && s.place != Place.HELPER &&
                TeamCore.members.value.any { it.id == me.id } && TeamCore.isTurnLive(sessionId)
        }
        if (!allowed()) return@withContext TeamTools.refuse("No active member session.")
        val q = try {
            fun arg(key: String) = args.optString(key).trim()
            val ref = arg("ref")
            TeamHistory.Query(
                action = arg("action").ifBlank { if (ref.isBlank()) "search" else "read" },
                query = arg("query"), chat = arg("chat"), ref = ref, cursor = arg("cursor"),
                from = TeamHistory.date(arg("from"), false), until = TeamHistory.date(arg("to"), true),
                limit = args.optInt("limit", 5), radius = args.optInt("radius", 2), offset = args.optInt("offset", 0)
            ).also {
                require(it.query.length <= 500) { "Use a shorter search phrase." }
            }
        } catch (e: IllegalArgumentException) {
            return@withContext TeamTools.refuse(e.message.orEmpty())
        }
        val db = TeamCore.db
        val reader = TeamHistory(me, db.chats(), db.sessions(me.id, includeArchived = true), HistoryStore())
        try {
            val page = reader.page(q)
            if (!allowed() || !reader.stillVisible(page, db::chat, db::session)) TeamTools.refuse("History access expired.")
            else TeamTools.text(TeamHistory.render(page, q))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            TeamTools.refuse(e.message.orEmpty())
        } catch (_: Exception) {
            TeamTools.refuse("History unavailable.")
        }
    }

    private class HistoryStore : TeamHistory.Store {
        private val db = TeamCore.db
        private val names = TeamCore.members.value.associate { it.id to it.name }
        private val titles by lazy { TeamCore.vm.allConversations.value.associate { (it.agent to it.id) to it.title } }

        override fun title(session: TeamSession) =
            titles[session.agent to session.nativeChatId]?.takeIf { it.isNotBlank() && it != "New Chat" } ?: session.title

        override fun lines(chat: TeamChat, accept: (TeamHistory.Entry) -> Boolean) {
            var before = Long.MAX_VALUE
            while (true) {
                val rows = db.lines(chat.id, limit = 64, beforeSeq = before)
                for (l in rows.asReversed()) {
                    val who = when (l.speaker) {
                        "core", "user" -> l.speaker
                        else -> names[l.speaker] ?: "former member"
                    }
                    if (accept(TeamHistory.Entry(l.seq.toString(), l.createdAt, who, TeamHistory.clean(l.text)))) return
                }
                if (rows.size < 64) return
                before = rows.first().seq
            }
        }

        override fun life(memberId: String, accept: (TeamHistory.Entry) -> Boolean) {
            var before = Long.MAX_VALUE
            while (true) {
                val rows = db.lifeSince(memberId, 0, limit = 64, beforeSeq = before)
                for (l in rows.asReversed()) {
                    if (accept(TeamHistory.Entry(l.seq.toString(), l.at, "life", TeamHistory.clean(l.text), TeamHistory.clean(l.place)))) return
                }
                if (rows.size < 64) return
                before = rows.first().seq
            }
        }

        override suspend fun dm(session: TeamSession, accept: (List<ChatMessage>) -> Boolean) =
            TeamCore.engine.historyPages(session, accept)
    }
}
