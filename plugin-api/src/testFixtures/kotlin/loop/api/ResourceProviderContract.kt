package loop.api

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The behavior every [ResourceProvider] must show (m4-24): [ResourceProvider.prepare], [ResourceProvider.release], the
 * read only check and [ResourceProvider.recover]. A provider's test extends this class and supplies providers that
 * share one machine, a fake one for a provider tested against fake `xcrun simctl` or `adb` scripts, so a second
 * provider built by [provider] plays a restart of Loop after a crash. Since bl-208 a prepare runs again for the same
 * attempt leaves nothing behind once released, as Loop calls it again when the outcome of the first was lost. Since m5-26
 * what a check holding the resource needs in its sandbox profile is absolute and asks nothing of the machine.
 */
public abstract class ResourceProviderContract {
    /** A new provider over the fixture's machine. Each call plays a new process of Loop on the same machine. */
    protected abstract fun provider(): ResourceProvider

    /** A resource of one of the provider's kinds that the fixture's machine can make usable. */
    protected abstract fun resource(): ResourceDeclaration

    /**
     * Whether the fixture's machine still holds something [ResourceProvider.prepare] made for [resource], such as a
     * booted simulator, read from the machine itself, never through the provider. Always false for a provider that
     * leaves nothing behind.
     */
    protected abstract fun leftBehind(resource: ResourceDeclaration): Boolean

    /**
     * Changes [resource] on the fixture's machine as a careless holder would, so the read only check has a difference
     * to report. False when the fixture cannot, which skips that case.
     */
    protected open fun dirty(resource: ResourceDeclaration): Boolean = false

    /** The attempt each prepare of the contract is for. */
    private val attempt = AttemptId("contract-attempt")

    private fun holderOf(
        resource: ResourceDeclaration,
        kind: String = resource.kind,
    ) = ResourceHolder(ProjectId("contract-project"), kind, resource.id, attempt.value)

    @Test
    public fun `the provider serves at least one kind, the kind of the resource among them`() {
        val kinds = provider().kinds

        assertTrue(kinds.isNotEmpty(), "the provider serves no kind")
        assertTrue(kinds.none { it.isBlank() }, "the provider serves a blank kind: $kinds")
        assertTrue(resource().kind in kinds, "the provider does not serve ${resource().kind}, the kind of the fixture's resource: $kinds")
    }

    @Test
    public fun `prepare returns what the agent needs as non blank keys and values`() {
        val prepared = provider().prepare(resource(), attempt)

        assertTrue(
            prepared.all { (key, value) -> key.isNotBlank() && value.isNotBlank() },
            "prepare returned a blank key or value: $prepared",
        )
    }

    @Test
    public fun `a released resource prepares again for the next holder, with the same keys`() {
        val provider = provider()
        val resource = resource()

        val first = provider.prepare(resource, attempt)
        provider.release(resource)
        val second = provider.prepare(resource, attempt)
        provider.release(resource)

        assertEquals(first.keys, second.keys, "the second prepare gave other keys")
    }

    @Test
    public fun `a prepare run again for the same attempt, its first outcome lost, leaves nothing behind after one release`() {
        val provider = provider()
        val resource = resource()

        val first = provider.prepare(resource, attempt)
        val again = provider.prepare(resource, attempt)
        provider.release(resource)

        assertEquals(first.keys, again.keys, "the second prepare gave other keys")
        assertFalse(leftBehind(resource), "a second prepare for the same attempt left what the first made after release")
        assertEquals(emptyList(), provider.readOnlyCheck(resource), "the read only check found differences after release")
    }

    @Test
    public fun `a resource prepared and released untouched passes the read only check`() {
        val provider = provider()
        val resource = resource()

        provider.prepare(resource, attempt)
        provider.release(resource)

        assertEquals(emptyList(), provider.readOnlyCheck(resource), "the read only check found differences on an untouched resource")
    }

    @Test
    public fun `a difference the holder left is reported by the read only check after release`() {
        val provider = provider()
        val resource = resource()
        provider.prepare(resource, attempt)
        assumeTrue(dirty(resource), "the fixture cannot change this resource")

        provider.release(resource)
        val differences = provider.readOnlyCheck(resource)

        assertTrue(differences.isNotEmpty(), "the read only check missed the difference the holder left")
        assertTrue(differences.none { it.isBlank() }, "the read only check gave a blank line: $differences")
    }

    @Test
    public fun `recover with no live holder of the resource removes what a crashed run left, and the resource prepares again`() {
        val resource = resource()
        provider().prepare(resource, attempt)

        val restarted = provider()
        restarted.recover(listOf(holderOf(resource, kind = "loop-contract-unserved-kind")))

        assertFalse(leftBehind(resource), "recover left what the crashed run prepared")
        restarted.prepare(resource, attempt)
        restarted.release(resource)
        assertEquals(emptyList(), restarted.readOnlyCheck(resource), "the read only check found differences after recover")
    }

    @Test
    public fun `recover leaves the resource of a live holder alone`() {
        val resource = resource()
        provider().prepare(resource, attempt)
        val before = leftBehind(resource)

        provider().recover(listOf(holderOf(resource)))

        assertEquals(before, leftBehind(resource), "recover changed the resource of a live holder")
    }

    @Test
    public fun `recover with no live lock at all succeeds`() {
        provider().recover(emptyList())

        assertFalse(leftBehind(resource()), "recover left something on a resource nobody prepared")
    }

    @Test
    public fun `m5-26 what a check holding the resource needs names absolute folders, sockets and services, and prepares nothing`() {
        val home = Path.of("/Users/contract")
        val needs = provider().sandboxNeeds(resource(), home, home.resolve("workspaces/contract-1"))

        assertTrue(needs.writable.all { it.isAbsolute }, "a folder the check needs is relative: ${needs.writable}")
        assertTrue(needs.unixSockets.all { it.isAbsolute }, "a socket the check needs is relative: ${needs.unixSockets}")
        assertTrue(needs.machServices.none { it.isBlank() }, "a mach service the check needs is blank: ${needs.machServices}")
        assertFalse(leftBehind(resource()), "asking for the needs of a check prepared the resource")
    }
}
