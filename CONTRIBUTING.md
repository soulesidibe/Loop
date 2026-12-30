# Contributing to Loop

Thanks for your interest in Loop. It is a solo project for now, built in the open.

## What is welcome today

You do not need to write code to help. The most useful thing today is to run Loop on a project and say where it stopped you.

- **Feedback on your first run.** Write it in the **First run** category of [Discussions](https://github.com/soulesidibe/Loop/discussions). Say which step stopped you, and how long it took to get there.
- **Questions.** Ask them in [Discussions](https://github.com/soulesidibe/Loop/discussions) too.
- **Bug reports.** Open an issue with the [bug report form](https://github.com/soulesidibe/Loop/issues/new?template=bug.yml). The form asks what you ran, what happened and your version of Loop. The output of `loop doctor`, `loop trace <issue>` and `loop show <attempt>` helps a lot.
- **Ideas.** Open an issue with the [idea form](https://github.com/soulesidibe/Loop/issues/new?template=idea.yml). Say what you are trying to do, not only the feature you want.

Issues and discussions are public. Before you paste an output, remove tokens, private names and private code.

A new issue gets the label `needs-triage`. The maintainer reads it, then changes the label or asks you for more information. Loop never works an issue from outside the project directly. For that work, the maintainer writes a new issue that links to yours. One person maintains Loop, so there is no fixed response time.

## Pull requests

Outside pull requests are not accepted yet. Loop's design changes quickly, and Loop works its own backlog. So a pull request from outside would most likely conflict with work that is already planned. This will change when the design is stable. Until then, propose a change with the idea form.

## Security

Do not open a public issue for a security problem. See [`SECURITY.md`](SECURITY.md).

## When pull requests open

Contributions will be accepted under the [Developer Certificate of Origin](https://developercertificate.org/) (DCO). Each commit must have a sign off line. Add it with `git commit -s`:

```
Signed-off-by: Your Name <you@example.com>
```

The sign off line certifies that you wrote the change, or have the right to submit it, under the license of the project, Apache 2.0. When you contribute, you agree that your contribution is licensed under the [Apache License 2.0](LICENSE).

## How the project works

- The issues that the maintainer and Loop work on are mostly on GitHub (`soulesidibe/Loop`). The remaining legacy backlog files are in [`.loop/issues/`](.loop/issues/). [`docs/agents/issue-tracker.md`](docs/agents/issue-tracker.md) describes this setup.
- [`CONTEXT.md`](CONTEXT.md) defines the terms. The decisions are in [`docs/adr/`](docs/adr/) and [`docs/spec-decisions.md`](docs/spec-decisions.md).
- Code comments, docs and commit messages use sentence case and no em or en dashes. The docs also follow [`docs/agents/writing.md`](docs/agents/writing.md).
- `./gradlew build` must pass. It is the check that CI runs.
