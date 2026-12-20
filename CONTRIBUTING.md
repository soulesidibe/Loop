# Contributing to Loop

Thanks for your interest in Loop. It is a solo project for now, built in the open.

## What is welcome today

GitHub issues are the primary tracker of the project. They are also the place for anyone outside the project. The remaining legacy backlog items are still in `.loop/issues/`. This backlog only gets smaller as its items close.

- **Bug reports.** Open a GitHub issue with what you ran, what you expected and what happened. The output of `loop trace <issue>` and `loop show <attempt>` helps a lot. Before you paste this output, make sure that it holds no secret.
- **Ideas and questions.** Open a GitHub issue. Say what you are trying to do, not only the feature you want.

## Pull requests

Outside pull requests are not accepted yet. Loop's design changes quickly, and Loop works its own backlog. So a pull request from outside would most likely conflict with work that is already planned. This will change when the design is stable. Until then, the best way to propose a change is an issue that describes the change.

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
