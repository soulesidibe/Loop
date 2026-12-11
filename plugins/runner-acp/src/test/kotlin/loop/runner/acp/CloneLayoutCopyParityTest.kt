package loop.runner.acp

import loop.api.CloneLayout
import loop.api.CloneLayoutContract
import java.nio.file.Path

/**
 * bl-254: the clone layout check as the ACP runner calls it, the shared [CloneLayout] of the plugin API since Loop-345,
 * and the runner's own [ProtectedRootsCheck.clonePins].
 */
class CloneLayoutCopyParityTest : CloneLayoutContract() {
    override fun refusal(
        workspace: Path,
        refStorage: (Path) -> List<String>,
    ): String? = CloneLayout.refusal(workspace, refStorage)

    override fun pins(realWorkspace: Path): Map<String, String> = ProtectedRootsCheck.clonePins(realWorkspace)
}
