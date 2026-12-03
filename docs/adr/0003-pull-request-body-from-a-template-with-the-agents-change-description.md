# The pull request body comes from a template, with the agent's change description

The body of a pull request Loop delivers was built only from the verification's facts, never from the agent's words: the attempt id, the workspace fingerprint, one line per check with its raw command, exit code and evidence file name, and a count of judgment calls. A reviewer who does not run Loop, or a reader who is not a developer, could not tell from it what changed, how, or which judgment calls were left to them. The history of the attempts is kept in the store, but only on the operator's machine, so the pull request is the one place a reader on GitHub sees.

The body now has three parts. First the agent's change description, a new structured field of the result file (`what` in plain words, `how` for the reviewer, `decisions` and why), shown under a heading that names it as the agent's words. Then the proof, built from facts as before: each check by its acceptance criterion text or a `name:`, the judgment calls as an unticked checklist, the agent's residual human steps and follow-ups, and one line from facts per earlier attempt that was refused or sent back. Last, the technical facts folded in a `<details>` block, with `loop show` named for the full history. The verdict still rests only on facts; the agent's words describe the change and never prove it.

The layout is one operator's choice, so it is a template, not code. A kind sets `delivery.pull_request.body_template`, rendered by the strict engine of prompt templates, with raw facts and ready made blocks of them. Without one, Loop's default renders the layout above. The change description is required in a `done` result only when the kind's template uses it, which Loop reads from the template when `WORKFLOW.md` loads. Whatever the template, Loop redacts the body, quotes every `@name`, caps the change description at 4000 characters and keeps the issue link line.

## Considered options

- **Facts only, written as sentences:** trustworthy, but it cannot say what changed or why, which is what a reader of a pull request needs most.
- **A writer session that reads the diff and writes the description:** tokens on every delivery, and a second model can misstate a change the working agent already understands.
- **The full history of attempts in the body:** it repeats what the store keeps and buries the change under process.
- **Toggles per section in `WORKFLOW.md`:** less to learn than a template, but every new layout would need a new switch.

## Consequences

An agent can write a wrong change description, and a reader may trust it. The heading that names it as the agent's words, the proof below it and the verdict resting only on facts are the answer, not a check of the prose. A template that breaks is refused at load, so delivery never fails on it halfway. The evidence summary comment on the issue, which the agent also reads, and the pull request title are unchanged.
