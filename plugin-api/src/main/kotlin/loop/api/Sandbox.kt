package loop.api

/**
 * Wraps the start of a process in an OS sandbox under a profile the core builds, such as macOS Seatbelt. See PLAN
 * section 11, Permissions and sandbox. Empty until m5-18 gives it its members (m5-03).
 */
public interface Sandbox

/**
 * Provides a [Sandbox] of one kind, such as `seatbelt`, as a plugin found through `ServiceLoader` like
 * [ResourceProvider]. See PLAN section 12, Plugins. Empty until m5-18 gives it its members (m5-03).
 */
public interface SandboxProvider
