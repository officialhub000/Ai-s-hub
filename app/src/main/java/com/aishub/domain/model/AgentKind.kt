package com.aishub.domain.model

/** Which coding agent owns a conversation. Fixed when the conversation is created. */
enum class AgentKind {
    AGY,
    CLAUDE,
    OPENCODE,
    CODEX;

    companion object {
        /**
         * The agents the app offers: Antigravity, Claude Code, OpenCode and Codex, as before. The user picks which
         * run on first launch (and in Settings → Agents); [com.aishub.data.agent.AgentPreferences] remembers it.
         */
        val AVAILABLE: Set<AgentKind> = setOf(AGY, CLAUDE, OPENCODE, CODEX)
    }
}
