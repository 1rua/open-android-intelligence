package com.openandroidintelligence.conversation.sanitizer

internal const val MAX_PEEL_ITERATIONS = 32

internal const val MAX_OPEN_TAG_SCAN = 512

/** 无歧义的强运行时遥测 KV 键，出现 1 条即可认定为边界元数据头。 */
internal val STRONG_RUNTIME_KV_KEYS = setOf(
    "browser time zone for this request",
    "injected context",
    "runtime context",
    "execution environment",
    "agent runtime",
    "workspace root",
    "working directory",
    "current working directory",
    "loaded skills",
    "active skills",
    "available skills",
    "session key",
    "device battery",
    "device network",
    "device locale",
    "client timezone",
    "request time zone",
)

/** 辅助运行时元数据 KV 键，需与至少 3 行全 KV 且包含时间/环境/工作区信息共现才剥离，防止误杀错误报告或备忘。 */
internal val ALL_RUNTIME_KV_KEYS = STRONG_RUNTIME_KV_KEYS + setOf(
    "current time",
    "local time",
    "current date",
    "time zone",
    "timezone",
    "utc time",
    "platform",
    "os",
    "os version",
    "app version",
    "hostname",
    "host",
    "device",
    "device model",
    "device state",
    "workspace",
    "repo root",
    "project root",
    "agent id",
    "session id",
    "thread id",
    "channel",
    "model",
    "locale",
)

internal val TEMPORAL_OR_ENV_ANCHOR_KEYS = STRONG_RUNTIME_KV_KEYS + setOf(
    "current time",
    "local time",
    "current date",
    "time zone",
    "timezone",
    "utc time",
    "workspace",
    "repo root",
    "project root",
    "agent id",
    "session id",
)

internal val BROWSER_TIMEZONE_LINE_REGEX = Regex(
    "(?im)^[ \\t]*Browser time zone for this request:[^\\r\\n]*(?:\\r?\\n|$)"
)

internal val MARKDOWN_AGENT_HEADER_REGEX = Regex(
    "(?i)^(?:#\\s*[A-Za-z0-9_.-]+\\.md instructions for [^\\r\\n]+|Instructions from:\\s*[^\\r\\n]+)"
)

internal val STANDALONE_INSTRUCTIONS_FROM_REGEX = Regex(
    "(?i)^Instructions from:\\s*(?:~?/?\\.?[A-Za-z0-9_./-]*AGENTS\\.md|[A-Za-z0-9_./-]+/(?:CLAUDE|GEMINI|HERMES|OPENCLAW|DSH|SOUL|TOOLS|MEMORY)\\.md)[^\\r\\n]*(?:\\r?\\n(?![ \\t]*\\r?\\n)[^\\r\\n]*)*"
)

internal val UNTRUSTED_METADATA_HEADER_REGEX = Regex(
    "(?i)^(?:[A-Za-z0-9][A-Za-z0-9 _/-]{0,60}\\s*\\(untrusted\\s+(?:metadata|context|content)[^)]*\\)|Untrusted\\s+context\\s*\\([^)]*\\))\\s*:\\s*(?:\\r?\\n|$)"
)

internal val CHATML_START_REGEX = Regex(
    "(?is)^<\\|im_start\\|>\\s*(?:system|developer|context|tool)\\b[\\s\\S]*?(?:<\\|\\s*im_end\\s*\\|>|$)"
)

internal val LLAMA_HEADER_REGEX = Regex(
    "(?is)^<\\|start_header_id\\|>\\s*(?:system|developer|context|tool)\\s*<\\|end_header_id\\|>[\\s\\S]*?(?:<\\|eot_id\\|>|$)"
)

internal val PIPE_ROLE_BLOCK_REGEX = Regex(
    "(?is)^<\\|(?:system|developer|context|tool)\\|>\\s*[\\s\\S]*?(?=<\\|(?:user|assistant|end|eot_id)\\|>|$)"
)

internal val CHATML_BODY_WRAPPER_PREFIX_REGEX = Regex(
    "(?is)^(?:<\\|im_start\\|>\\s*(?:user|assistant)\\s*\\r?\\n?|<\\|start_header_id\\|>\\s*(?:user|assistant)\\s*<\\|end_header_id\\|>\\s*\\r?\\n?|<\\|(?:user|assistant)\\|>\\s*\\r?\\n?)"
)

internal val CHATML_TRAILING_END_REGEX = Regex(
    "(?is)(?:<\\|\\s*im_end\\s*\\|>|<\\|eot_id\\|>|<\\|end\\|>)\\s*$"
)

internal val CHATML_TRAILING_OPEN_REGEX = Regex(
    "(?is)<\\|im_start\\|>\\s*(?:system|developer|context|tool)\\b[\\s\\S]*$"
)

internal val LLAMA_TRAILING_OPEN_REGEX = Regex(
    "(?is)<\\|start_header_id\\|>\\s*(?:system|developer|context|tool)\\s*<\\|end_header_id\\|>[\\s\\S]*$"
)

internal val BRACKET_PAIRED_START_REGEX = Regex(
    "(?is)^\\[(SYSTEM|System Context|System Message|System Notice|System Reminder|Developer Context|Runtime Context|Environment Context|Available Skills|Skills|Injected Context|Session Context|Device Context|Workspace Context)\\]"
)

internal val BRACKET_SECTION_KV_START_REGEX = Regex(
    "(?im)^\\[(?:System Context|Developer Context|Runtime Context|Environment Context|Available Skills|Injected Context|Session Context|Device Context|Workspace Context)\\]\\s*(?:\\r?\\n(?:(?![ \\t]*\\r?\\n)[^\\r\\n]*\\r?\\n?)+|$)"
)

internal val BRACKET_INLINE_PREFIX_REGEX = Regex(
    "(?im)^\\[(?:Current time|Local time|Time zone|Timezone|System|System Message|System Notice|System Reminder|Runtime|Context|Session|Channel|Workspace|Device(?:\\s+state)?)\\s*:\\s*[^\\]\\r\\n]+\\](?:[ \\t]*\\r?\\n|[ \\t]+|$)"
)

internal val BRACKET_INLINE_SUFFIX_REGEX = Regex(
    "(?im)(?:\\r?\\n|[ \\t]+|^)\\[(?:Current time|Local time|Time zone|Timezone|System|System Message|System Notice|System Reminder|Runtime|Context|Session|Channel|Workspace|Device(?:\\s+state)?)\\s*:\\s*[^\\]\\r\\n]+\\][ \\t]*$"
)

internal val OPENCLAW_WEEKDAY_TZ_PREFIX_REGEX = Regex(
    "(?m)^\\[(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun)\\s+\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}(?::\\d{2})?\\s+(?:UTC|GMT|[A-Za-z]+/[A-Za-z_]+|[+-]\\d{2}:?\\d{2})\\](?:[ \\t]*\\r?\\n|[ \\t]+|$)"
)

internal val OPENCLAW_SYSTEM_TIMESTAMP_PREFIX_REGEX = Regex(
    "(?im)^System:\\s*\\[\\d{4}-\\d{2}-\\d{2}[^\\]]*\\][^\\r\\n]*(?:\\r?\\n|$)"
)

internal val EXTERNAL_DELIMITER_START_REGEX = Regex(
    "(?is)^<<<(?:BEGIN_)?([A-Z0-9_][A-Z0-9_-]{2,63})(?:\\s+[^\\r\\n>]*)?>>>([\\s\\S]*?)<<<END_\\1(?:\\s+[^\\r\\n>]*)?>>>"
)

internal val EXTERNAL_DELIMITER_UNCLOSED_REGEX = Regex(
    "(?is)^<<<(?:BEGIN_)?(?:EXTERNAL_UNTRUSTED_CONTENT|SYSTEM_CONTEXT|RUNTIME_CONTEXT|MEMORY_CONTEXT|SKILLS|UNTRUSTED_CONTENT|INJECTED_CONTEXT)\\b[^>]*>>>[\\s\\S]*$"
)

internal val BANNER_BEGIN_REGEX = Regex(
    "(?im)^([-=]{3,})\\s*BEGIN\\s+(SYSTEM|DEVELOPER|RUNTIME|ENVIRONMENT|MEMORY|SKILLS|CONTEXT|INJECTED)(?:[A-Z0-9 _-]*)\\s*\\1\\s*(?:\\r?\\n|$)"
)

internal val HTML_COMMENT_CONTEXT_REGEX = Regex(
    "(?is)^<!--\\s*(?:BEGIN\\s+)?(?:SYSTEM|CONTEXT|DEVELOPER|SKILLS|RUNTIME|MEMORY|ENVIRONMENT|INJECTED|META)[A-Za-z0-9 _:-]*-->([\\s\\S]*?)<!--\\s*(?:END\\s+|/)?(?:SYSTEM|CONTEXT|DEVELOPER|SKILLS|RUNTIME|MEMORY|ENVIRONMENT|INJECTED|META)[A-Za-z0-9 _:-]*-->"
)

internal val HTML_COMMENT_SINGLE_CONTEXT_REGEX = Regex(
    "(?is)^<!--\\s*(?:SYSTEM|CONTEXT|MEMORY|RUNTIME|SKILLS|DEVELOPER)\\s*:[^\\r\\n]*[\\s\\S]*?-->"
)

internal val SKILL_SECTION_HEADING_REGEX = Regex(
    "(?im)^#{1,3}\\s*(?:Available Skills|Loaded Skills|System Context|Runtime Context|Environment Context|Injected Memory)\\s*(?:\\r?\\n|$)"
)

internal val KV_LINE_REGEX = Regex("^([A-Za-z][A-Za-z0-9 _-]{1,48}):\\s+\\S.*$")

internal val TRAILING_PARAGRAPH_SPLIT_REGEX = Regex("(?:\\r?\\n[ \\t]*){2,}")

internal val FENCE_START_REGEX = Regex("^[ ]{0,3}(`{3,}|~{3,})[^\\r\\n]*$")

internal val SUMMARY_WHITESPACE_REGEX = Regex("\\s+")

/** Claude Code 本地命令提醒（无外层 XML 标签包装形态）。 */
internal val CLAUDE_LOCAL_COMMAND_CAVEAT_REGEX = Regex(
    "(?is)^Caveat:\\s*The messages below were generated by the user while running local commands\\.[\\s\\S]*?(?:(?:\\r?\\n[ \\t]*){2,}|$)"
)

/** Claude Code 上下文压缩后的自动续接摘要注入前缀（无外层 XML 包装形态）。 */
internal val CLAUDE_SESSION_CONTINUATION_REGEX = Regex(
    "(?is)^This session is being continued from a previous conversation that ran out of context\\.[\\s\\S]*?(?:(?:\\r?\\n[ \\t]*){2,}|$)"
)
