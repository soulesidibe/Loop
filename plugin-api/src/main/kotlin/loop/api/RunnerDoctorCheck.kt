package loop.api

/**
 * One line a runner gives `loop doctor` (r1-10) through [RunnerProvider.doctor]: its [status], the check's [name], such
 * as `cli`, `version` or `sign in`, what it [found], and the [fix] of a line that is not [Status.OK], a command or a
 * step. `loop doctor` prints it as `<status> runner <kind> <name>: <found>. Fix: <fix>.` No text holds a secret value.
 */
public data class RunnerDoctorCheck(
    public val status: Status,
    public val name: String,
    public val found: String,
    public val fix: String? = null,
) {
    /** How a check went: [OK] passes, [WARN] is printed and does not fail `loop doctor`, [FAIL] makes it exit 1. */
    public enum class Status {
        OK,
        WARN,
        FAIL,
    }
}
