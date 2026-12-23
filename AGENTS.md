# AGENTS.md

Notes for AI agents (and humans) working on this repository.

## What this is

flow-bucket uses fun-bucket's functions to build reusable GitHub workflows,
which replace the hand-written workflows in bucket and other repositories.
It is the end-user layer of the bucket family: bucket is the foundation,
fun-bucket the tooling library (typed, with a command line), and a flow
strings fun-bucket's functions together with small glue, so it reads like a
workflow and can be run and debugged on a developer's machine. It is the
end user's code, not plumbing: plain functions threaded with `->`, nothing
clever, no buckets built here (fun-bucket returns them; a flow prints them
and takes their values). flow-bucket is not typed. A function another flow
would likely need goes into fun-bucket as a tool, not here.

A flow is a reusable workflow (`.github/workflows/<flow>.yml`, `on:
workflow_call`) whose steps are stages. A repository keeps only a config,
the flow's starting context (`.github/flow/<flow>.edn`). A stage is a
function of the context (and its arguments) returning the new one, threading
it through its steps. `bb flow <stage>` runs one: it reads the context from
`target/flow/context.edn`, runs the stage, records it under `:flow :stages`
(its arguments, ok, seconds, why it failed), writes the context back, and
prints what the stage set in it. A stage that throws failed: the context it
was given is handed on. The config itself is never written. Nothing a flow
decides is hard-coded: a default goes in `config/` (`_core.edn` for every
flow, or the flow's own `<flow>.edn`), where a repository's config and a
manual run's overrides can change it. A flow's workflow has two jobs,
because a job's runner is fixed before its steps run: `start` builds the
context, the main job takes `:runs-on`, `:timeout-minutes` and `:tools` from
it (`resume` writes it back to a file). A secret (a deploy key) goes only to
the YAML step that needs it, never into a stage or the context: the context
is printed and uploaded. Nothing from a config or overrides is evaluated or
resolved as code (no `eval`, no `resolve` of a symbol it names): they come
from a repository's file and a manual run's text field, and run in jobs
holding secrets.

The structure is still growing with the maintainer: ask before adding a new
kind of thing (a new top-level directory, a new way of declaring flows).

## Layout

Every flow has the same scope in each place: its workflow, its folder of
actions, its folder of code (and tests), its defaults. What flows share is in
`_core/` (the `_` keeps it first), organized by what it does.

```
.github/workflows/      checks.yml, mirror.yml, release.yml: the flows (reusable; GitHub wants them directly in
                        workflows/), each a start job, then its main jobs; test.yml (CI: this repository's own checks
                        flow, self: true)
.github/actions/
  _core/                start (the start job: setup, the start stage), resume (a main job's first step: the context's
                        tools, the context file), stage (one stage), setup, upload-context
  checks/               one folder per job's part, numbered in run order: 01-run (the stages checks/01-run, 02-report)
  mirror/               01-prepare (mirror/01-prepare), 02-publish (mirror/02-copy, 03-commit, 04-push)
  release/              01-check (release/01-prepare, 02-bump, 03-run-checks, 04-report-checks), 02-commit (01-prepare,
                        02-bump, 05-commit), 03-publish (06-push, the GitHub release, cljdoc)
src/flow_bucket/
  log.clj               what a flow prints: step (its name), spill (a call's logs and errors; gives its value,
                        throws when it failed), note (data)
  _core/                the runner, not used by the flows:
    context.clj         the context: read-file, write-file, defaults (config/), deep-merge, read-overrides, changes
    stage.clj           bb flow: start (defaults, config, overrides become the context), run (one stage), -main;
                        the context as the step's outputs on GitHub (fun-bucket's github/set-output)
    flow.clj            a whole flow here: its stages from the numbered files, plan, run; bb flow-run
  checks/               the checks flow, a file per stage: 01_run, 02_report
  mirror/               the mirror flow: 01_prepare, 02_copy, 03_commit, 04_push
  release/              the release flow: 01_prepare, 02_bump, 03_run_checks, 04_report_checks, 05_commit, 06_push
config/                 the defaults, on the classpath: _core.edn (every flow), checks.edn, mirror.edn, release.edn;
                        the repository's config goes over them, a manual run's overrides over both
test/flow_bucket/       mirrors src, one test file per namespace (real git commands and repositories, temporary
                        folders); helpers/ (temp, repos), and a flow's own helpers.clj (mirror/fixture too)
bb/                     babashka scripts for developers (agent_config: connect agents to clojure-mcp; lib_tests: the
                        test suite under babashka; fun_bucket_pin: pin:sync, pin:check, the workflows' fb commit
                        the same as deps.edn's); bb.edn runs them
.github/flow/           checks.edn (the checks CI runs: both test suites, the bb/ tests, the fb pin, lint)
.github/dependabot.yml  weekly pull requests moving the actions' commit pins (every action is pinned to a commit)
```

A flow's folder reads like its workflow, made for reading first: one file
per stage, numbered in the order the stages run, always two digits
(`01_prepare.clj`, `02_bump.clj`, ...; up to 99), so the folder sorts in run
order. The stage `release/01-prepare` is the `main` of
`flow-bucket.release.01-prepare` (`src/flow_bucket/release/01_prepare.clj`),
a function of the context and the stage's arguments. Its steps come first
in the file, each a plain function of the context returning the new one;
`main` is last and threads the context through them, one line each:

```clojure
(defn look-at-the-repository
  [{:keys [dir branch tag] :as ctx}]
  (log/step "look at the repository")
  (let [current (-> (git/branch :dir dir)
                    log/spill)
        tagged? (-> (git/tag-exists :name tag :dir dir)
                    log/spill)]
    (when (not= branch current)
      (throw (ex-info (str "a release is made from " branch ", this is " current) {})))
    (when tagged?
      (throw (ex-info (str "the tag " tag " already exists") {})))
    (assoc ctx :found {:branch current :tag-here tagged?})))

(defn main
  [ctx version]                           ; bb flow release/01-prepare 0.2.0
  (-> ctx
      (assoc :version version)
      check-the-version
      check-the-config
      fill-in-the-version
      look-at-the-repository
      take-the-checks))
```

A step starts with `(log/step "what it does")`, calls fun-bucket, and
spills each bucket it gets back with `log/spill`, which gives its value:
it prints what the call logged (the git command it ran, the version it set)
and its errors, not the value (the stage's `{:set ...}` shows what it kept),
and stops the stage there when the call failed. It is bucket's
`spouts/spill` with `:stdout [:logs :errors] :throw-fn (spouts/throw-when
:error)`. When a step finds a reason to stop,
it throws `(ex-info "why" {})`, plainly: the stage stops there and the
runner prints why. `log/note` prints data (what a step found, why it did
nothing). `checks/run` is spilled with bucket's `spouts/spill` and no
`:throw-fn`: its results are the value when a check failed, and the report stage fails then. Keep a
step's logic with it, in its stage's file, private helpers included (a
config check), even when another stage has something like it: a stage
reads on its own, and repetition between flows is fine (the release's
checks stages repeat the checks flow's). `_core/` is the runner: the flows
use only `flow-bucket.log`, bucket's `spill` (for `checks/run`) and fun-bucket. A stage taking
any number of arguments (`[ctx & ids]`) sets them itself, and removes the
key when there are none, so an earlier run's are not taken. Write a call
and what is done with its result as a pipeline, read top to bottom; when
the value goes on into the context, name it:

```clojure
(let [commit (-> (git/head :dir dir)
                 log/spill)]
  (assoc ctx :commit commit))
```

A function passed to
another (`map`, `remove`, `reduce`, a `str/replace`) is a named private
helper next to its use, not an anonymous `(fn ...)`, given what it needs
from the caller with `partial`: `(mapv (partial with-version version)
paragraphs)`. A regex is a named private `def` at the top of its
file, its docstring an example of what it matches, so the code says what it
looks for: `(re-matches stage-file-pattern file-name)`, not the literal.

File names use `_` (Clojure finds `01-prepare` in
`01_prepare.clj`); everything else is kebab-case. A flow's actions are
numbered the same way, in the order the jobs use them (`release/01-check`,
`02-commit`, `03-publish`), each its stages in order (`_core/stage` for
each); `_core/`'s actions are shared pieces, not steps, and keep plain names; a step that holds a secret stays
in the workflow, never in an action or a stage. Actions are used from
flow-bucket's checkout at `.flow/flow-bucket`, so their `uses:` paths start
there.

What a run prints: `=== <stage>` as each stage starts, `-- <step>` as each
step does, the log lines of what it called (bucket's standard lines, with
the time and level), `{:set {...}}` (what the stage changed in the context),
and `=== <stage>: done in 1.2s`, or `FAILED` with why. A mistake in the code
(an exception that is not an `ex-info`) prints its stack trace too.

Running a flow here: `bb flow-run <flow> <config> [args]` (or `flow/run` in
a REPL) runs start and the flow's stages in file order through the same
runner as `bb flow`, so a local run writes the same context. It finds the stages from the files, so a new stage file is in it; the
`the-actions-agree` test checks the actions name the same stages in the
same order. Two markers on a stage's `main` keep it doing what the workflow
does (`(def ^:flow/always main ...)`): `{:flow/always true}` runs it after a stage failed (the action's
`if: ${{ !cancelled() }}`), `{:flow/publishes true}` (pushes) stops a local
run before it, as what comes before it on GitHub (the deploy, the target's
checkout with its key) holds secrets that never reach a stage.

Debugging a failed run: a failed stage hands on the context it was given,
so the context file holds what it started from, and its last `:flow
:stages` entry names it, its arguments and why it failed. The workflow
uploads `.flow/run/` (where the actions keep the context, not `target/`,
which the project's own build may clean: a deploy's jar build does; the
flow-context artifact; the run's summary says
how to get it when a job failed). From the repository the flow ran in, at
that commit, with flow-bucket next to it, run the stage again on it:

```bash
gh run download <run-id> -R <owner/repo> -n flow-context -D target/flow-debug
bb --config ../flow-bucket/bb.edn flow release/01-prepare 0.2.0 --context target/flow-debug/context.edn
```

or call it at a REPL: `(release.01-prepare/main (context/read-file
"target/flow-debug/context.edn") "0.2.0")`, or one step of it, since each
is a function of the context. The context holds no secrets: no stage ever
has one.

## Code style

Plain readable code that an end user could have written: functions
threaded with `->`, named helpers instead of `(fn ...)` or `#(...)`, no
macros, nothing clever. Unlike bucket
and fun-bucket, a failure here is an exception (`(throw (ex-info "why"
{}))`): a stage is a script, and it stops at the first problem. The only
buckets are the ones fun-bucket returns, printed and unwrapped with
`log/spill` (bucket's `spouts/spill`). The code must load and run in babashka as well as on the
JVM.

## Working on it

Development happens in the devenv shell (`devenv shell`, or direnv): it
provides every tool at the version in `devenv.lock`, on Linux, macOS and
Windows through WSL. Scripts for developers are written for babashka, not
bash, so they don't depend on the platform's shell.

- Run all tests: `clojure -M:test`, then `bb test:lib` (the same suite
  under babashka; `*_jvm_test.clj` files are skipped) and `bb test:bb`.
- Lint: `clj-kondo --lint src test bb` should report no warnings, and
  actionlint none on the workflows. It checks the local actions too when
  `.flow/flow-bucket` points at this checkout:
  `mkdir -p .flow && ln -sfn "$PWD" .flow/flow-bucket && actionlint`.
- Run a flow locally from the repository it checks:
  `bb --config ../flow-bucket/bb.edn flow start checks .github/flow/checks.edn`, then
  `... flow checks/01-run` (or `checks/01-run jvm lint`) and `... flow checks/02-report`.
- bucket and fun-bucket are pinned in deps.edn: fun-bucket (internal, not
  on Clojars) by its git tag and commit, bucket by commit until its next
  release is on Clojars (then `:mvn/version`). fun-bucket pins the same
  bucket: move both together. A change to either reaches flow-bucket only
  when the pin moves (push it, tag fun-bucket, then update deps.edn and run
  `bb pin:sync`).
- REPL: `clojure -M:nrepl` (or `devenv up`) starts nREPL with CIDER
  middleware and writes `.nrepl-port`; clojure-mcp (the `:mcp` alias)
  connects through it. Each developer lists their agents in
  `devenv.local.nix` (not committed; see `devenv.local.nix.example`), and
  the shell installs them and runs `agent-config` for them. The agent names
  live in `agentPackages` in `devenv.nix` and `agents` in
  `bb/agent_config.clj`: keep them in step.
- The devenv setup and bb/ scripts are copies of bucket's. A fix to them
  probably belongs in all three repositories.
- A workflow learns which flow-bucket commit it is (the caller's `@ref` in
  `uses`) from its start job's OIDC token (`job_workflow_ref`,
  `job_workflow_sha`), since GitHub gives a called workflow no context of its
  own: callers grant `id-token: write` and pass no ref. fun-bucket's `fb
  github workflow-commit` reads it, run by bb from the fun-bucket commit
  deps.edn pins (`:deps/root "cli"`), before flow-bucket is checked out: no
  shell in the workflows. `bb pin:sync` writes that commit into checks.yml,
  mirror.yml and release.yml; `bb pin:check` (CI) fails when they differ.
  Only the start job asks for the token; later jobs get the commit from its
  outputs.
- CI: test.yml calls this repository's own checks.yml (`uses: ./...`, `self:
  true`), so a change to a flow is checked by that same change: the stages
  run from the commit under test, not from main. The checks are in
  `.github/flow/checks.edn`; `bb flow start checks .github/flow/checks.edn`, then
  `bb flow checks/01-run` and `bb flow checks/02-report` run them here. The flow
  pins the Clojure CLI and babashka to the versions in `devenv.lock`: when
  devenv updates them, change `:tools` in config/_core.edn
  (and the setup action's defaults, which only the start job uses).
- Nothing is committed unless asked.
