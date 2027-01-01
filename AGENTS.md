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
clever, no buckets handled by hand (fun-bucket returns them; a flow makes its
calls through `log/call`, which logs what the step is doing into them,
prints them and gives their values). flow-bucket is not typed. A function another flow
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
manual run's overrides can change it. A default is generic, never one
user's infrastructure: no domain, region, host, app or address of ours
(those are nil, the flow's first stage asks for them, and the repository's
config names them; examples in comments may use them). A flow's workflow has two jobs,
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
.github/workflows/      app-deploy.yml, checks.yml, dns.yml, mirror.yml, nixos-deploy.yml, nixos-provision.yml, release.yml: the flows (reusable; GitHub wants them directly in
                        workflows/), each a start job, then its main jobs; test.yml (CI: this repository's own checks
                        flow, self: true)
.github/actions/
  _core/                start (the start job: setup, the start stage), resume (a main job's first step: the context's
                        tools, the context file), stage (one stage), setup, upload-context
  checks/               one folder per job's part, numbered in run order: 01-run (the stages checks/01-run, 02-report)
  mirror/               01-prepare (mirror/01-prepare), 02-publish (mirror/02-copy, 03-commit, 04-push)
  app-deploy/           01-build (02-build), 02-release (01-plan, 03-ship, 04-release, 05-verify, 06-prune)
  dns/                  01-plan (dns/01-plan), 02-apply (01-plan, 02-apply, 03-verify)
  nixos-deploy/         01-check (01-plan, 02-check, 03-dry-run), 02-deploy (01-plan, 02-check, 04-deploy, 05-verify)
  nixos-provision/      01-prepare (01-plan, 02-droplet, 04-host-config with :pr: the pull request), 02-install
                        (every stage, after it was merged)
  release/              01-check (release/01-prepare, 02-bump, 03-run-checks, 04-report-checks), 02-commit (01-prepare,
                        02-bump, 05-commit), 03-publish (06-push, the GitHub release, cljdoc)
src/flow_bucket/
  log.clj               what a flow prints: step (its name), call (a fun-bucket call with the step's sentences
                        in its bucket, printed; gives its value, throws when it failed), say (sentences
                        about no call), listed, note (data)
  _core/                the runner, not used by the flows:
    context.clj         the context: read-file, write-file, defaults (config/), deep-merge, read-overrides, changes
    stage.clj           bb flow: start (defaults, config, overrides become the context), run (one stage), -main;
                        the context as the step's outputs on GitHub (fun-bucket's github/set-output)
    flow.clj            a whole flow here: its stages from the numbered files, plan, run; bb flow-run
    tracing.clj         :logging :traced and :full: which functions a stage traces, and how it prints them
  checks/               the checks flow, a file per stage: 01_run, 02_report
  mirror/               the mirror flow: 01_prepare, 02_copy, 03_commit, 04_push
  release/              the release flow: 01_prepare, 02_bump, 03_run_checks, 04_report_checks, 05_commit, 06_push
  app_deploy/           the app-deploy flow (one app's release onto a host, a folder per release): 01_plan, 02_build, 03_ship,
                        04_release (pauses), 05_verify (puts the old release back when the new one fails), 06_prune
  dns/                  the dns flow (a domain's records, as the config says, through DigitalOcean): 01_plan,
                        02_apply (pauses), 03_verify
  nixos_deploy/         the nixos-deploy flow (a host's NixOS configuration, deploy-rs): 01_plan, 02_check,
                        03_dry_run, 04_deploy (pauses), 05_verify
  nixos_provision/      the nixos-provision flow (a NixOS droplet from scratch; here, or nixos-provision.yml in two parts):
                        01_plan, 02_droplet, 03_host_key, 04_host_config, 05_check, 06_dns (pauses), 07_install,
                        08_verify, 09_shrink, 10_finish
config/                 the defaults, on the classpath: _core.edn (every flow), checks.edn, mirror.edn, release.edn,
                        app-deploy.edn, dns.edn, nixos-deploy.edn, nixos-provision.edn;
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
  (let [current (log/call git/branch {:dir dir}
                          {:trying "which branch this is"
                           :found on-branch})
        tagged? (log/call git/tag-exists {:name tag :dir dir}
                          {:trying (str "whether " tag " exists here")
                           :found (partial tag-found tag "here")})]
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

A run's output is read by the person running it, so every step tells
them, in plain sentences, what it tries, what came back and what it does
about it. A fun-bucket call is made with `log/call`, which takes the
function, its options (one map; `{}` for none) and the step's sentences,
logs them in the call's own bucket around what the call logged, prints it
all (bucket's format), and gives the value, or throws when the call failed:

```clojure
(let [droplets (log/call ocean/droplets (assoc (access ctx) :name host)
                         {:trying (str "look for a droplet named " host)
                          :found (partial droplets-found host)       ; from the value
                          :so (partial droplet-decision ctx)})]
  ...)
```

Each sentence is a string, a named function of the call's value giving one
(given what else it needs with `partial`; nil for none), or a vector of
those for several lines (a nil in it adds nothing, so `(when ...)` makes
one conditional). `:found` and `:so` are left out when the call failed,
unless its bucket still holds a value worth describing (`checks/run`
fails holding every check's result, and keeps them; `checks/report` fails
holding `false`, and doesn't). `:keep-going true` gives a failed call's
value instead of throwing (`checks/run`'s results, which the report stage
judges). A call with nothing to say takes `{}`. Sentences about no call
(what a config check found, a decision made after a check that may throw)
go through `log/say`, with the same keys: `(log/say {:so "nothing to
push: the target was up to date"})`. `log/listed` makes a list read as one
(`"fra1 and ams3"`, `"a or b"`, `"none"`). Say what a value means, not
only the value (`"droplet 636183783 is active, at s-1vcpu-1gb"`), and when
a step decides something (adopt, skip, fall back), say so and why. A step
with nothing to do says that too. `log/note` (data) is left for data worth
showing as it is.

How much a run prints is the context's `:logging` (config/_core.edn, so
every flow has it; a repository's config, or `--overrides '{:logging
:full}'` for one run, changes it): `:standard` (the default) prints the
sentences and each call's own entries; `:traced` also runs each stage
traced (`_core/tracing.clj`: bucket's `with-tracing` and `fill`, streamed
as it goes), so every step function and every public fun-bucket function
it reaches shows as `-->` / `<--`, nested, with the sentences under their
step; `:full` is debug mode: the same, with each call's `args:` and
`returning:`, cut short, as `fb --trace` shows them (the token and other
marked secrets stay `<redacted>`). In a traced stage `log/call` and
`log/say` print the sentences (the trace puts them under the step) and the
call's entries come from the trace. start is never traced.

A step starts with `(log/step "what it does")` and makes its calls with
`log/call`, which prints what each call logged (the git command it ran, the
version it set) and its errors, not the value (the stage's `{:set ...}`
shows what it kept), and stops the stage there when the call failed. When a step finds a reason to stop,
it throws `(ex-info "why" {})`, plainly: the stage stops there and the
runner prints why. `checks/run` is called with `:keep-going`: its results are the value when a check failed, and the report stage fails then. Keep a
step's logic with it, in its stage's file, private helpers included (a
config check), even when another stage has something like it: a stage
reads on its own, and repetition between flows is fine (the release's
checks stages repeat the checks flow's). `_core/` is the runner: the flows
use only `flow-bucket.log` and fun-bucket. A stage taking
any number of arguments (`[ctx & ids]`) sets them itself, and removes the
key when there are none, so an earlier run's are not taken. When a call's
value goes on into the context, name it:

```clojure
(let [commit (log/call git/head {:dir dir} {:found (partial committed tag)})]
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
checkout with its key) holds secrets that never reach a stage. A third,
`{:flow/pause true}`, stops a local run before a stage that erases or
changes something outside, so what came before can be read first (the
nixos-provision flow pauses before 06-dns); `bb flow-run <flow> --from
<stage> [its args]` goes on from the context the run left, without start
(the stage's args are the first stage's; `--overrides` goes only to start).
A run `--from` still stops before a stage that publishes.

A flow whose stages reach outside on purpose (the nixos-provision flow
creates a droplet) takes its secrets the same way: never in the context,
only by name. fun-bucket reads the DigitalOcean token from
`DIGITALOCEAN_TOKEN` (or the `:credential-source` the config names), and an
SSH key from the `:identity` file or the `:key-source`.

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
{}))`): a stage is a script, and it stops at the first problem. Flows don't
handle buckets: `log/call` and `log/say` build, print and unwrap them
(bucket's `spouts/spill`). The code must load and run in babashka as well as on the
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
  on Clojars) by its git tag and commit, bucket by its version on Clojars
  (`:mvn/version`). fun-bucket uses the same bucket: move both together. A change to either reaches flow-bucket only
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
