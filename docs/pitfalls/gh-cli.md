# gh CLI: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## GH-01

- **Always write a PR/issue body to a file and pass `--body-file`. Never `--body` with an
  inline string.** Not "when it contains backticks" — *always*, because you decide the flag
  before you know what the final text will contain. Backticks in a double-quoted string are
  command substitution, so zsh *executes* them and silently drops them from the text: on #2890
  `` `steps.deps.outputs.changed == 'true'` `` was run as a command and the published body read
  "PRs ()" — valid markdown, no error, nothing in `gh`'s output to notice. The failure is
  invisible unless you re-read the *published* body, which nobody does.
  This bullet was written after the first occurrence and the same mistake happened **twice more
  the same day** (#2919's correction comment lost a clause to `command not found:
  auto-deploy.yml`). Knowing the rule does not help, because the moment of choice is when the
  text is still an idea. Only the unconditional habit does. Same trap for `--comment`,
  `gh release create --notes` and `-f body=`; for an edit, `-F body=@file`.
  If you did use `--body`, re-read what was published (`gh pr view <n> --json body`) — grep it
  for `()` and for the phrases you meant to include.
  **And `--body-file` has its own consequence: GitHub applies `.github/PULL_REQUEST_TEMPLATE.md`
  only when no body is supplied, so a PR opened this way never carries the `## Security checklist`
  section — which the enforced `security-checklist-money-path` gate requires on any PR touching a
  money-path service.** The two rules are both right and cannot both be followed without a third
  step: append that block to the body file yourself. Measured 2026-09-05: 50 of 67 open PRs had no
  such section at all (#8757). The remediation is now cheap — the gate reads the LIVE body since
  #8940, so editing the description and re-running is enough, where it previously needed an
  otherwise-pointless empty commit to re-emit the event.

## GH-03

- **`--delete-branch` on a stacked parent CLOSES the child PR, and that is not reversible.**
  Deleting the base branch makes GitHub close every PR targeting it; a closed PR whose base is gone
  can be neither reopened nor retargeted — `reopenPullRequest` answers `Could not open the pull
  request` and `updatePullRequest` answers `Cannot change the base branch of a closed pull request`.
  The only way back is a rebase onto the new `main` and a **new** PR, losing the number, the review
  history and the comment thread. The failure is silent at merge time: `gh pr merge` prints nothing
  about the child and the merge itself succeeds, so it reads as clean from every angle you would
  normally check. Either retarget each child to `main` *before* merging the parent, or merge without
  `--delete-branch` and clean up once the whole stack has landed. `--delete-branch` is only safe on a
  leaf — check `gh pr list --base <branch>` first (#3055 closed #3063, reopened as #3111).
