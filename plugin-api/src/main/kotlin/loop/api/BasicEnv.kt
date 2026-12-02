package loop.api

/**
 * The basic host names every agent, check, reviewer and hook keeps (m5-11, m5-12): what a login, the Keychain, temp
 * files and the locale need. Paths, not secrets. Every `LC_*` name too, see [isBasicEnvName].
 */
public val BASIC_ENV_NAMES: Set<String> = setOf("HOME", "PATH", "USER", "LOGNAME", "SHELL", "TMPDIR", "LANG", "TERM")

/** The prefix of the locale names (`LC_ALL`, `LC_CTYPE` and so on), basic names too. */
public const val BASIC_ENV_PREFIX: String = "LC_"

/** True when [name] is one of the [BASIC_ENV_NAMES] or a locale name. */
public fun isBasicEnvName(name: String): Boolean = name in BASIC_ENV_NAMES || name.startsWith(BASIC_ENV_PREFIX)
