# Agent notes

The coding agents' sandbox as a Nix flake. `README.md` is the documentation for
people (install, settings, the binary cache), `docs/agent-sandbox.md` says how the
sandbox works. This file holds the rules, and what an agent would otherwise get wrong.

## Where things are

- `flake.nix`: the outputs (`homeManagerModules`, `nixosModules`, `lib`, `packages`,
  `checks`). `default.nix`: the same for Nix without flakes.
- `nix/module/`: the module (`programs.agent-sandbox.*`), without Home Manager. Its
  `default.nix` header lists its files. A script of the module goes into
  `nix/module/inside/` when it runs in the sandbox, and into `nix/module/outside/` when
  it runs outside it. A check that the agent must not get past is never only in
  `inside/`. `nix/home-manager.nix`, `nix/standalone.nix`,
  `nix/nixos.nix`: how the module gets into a home, a package, a NixOS system.
- `nix/lib/`: Nix functions that the module uses (`checks.nix`, `parts.nix`, `scripts-command.nix`,
  `self-updating.nix`).
- `scala/`: the program `agent-sandbox` (Scala Native, `project.scala` at the root).
  `scala/mains/`: one file per subcommand, and `Commands.scala`, the dispatcher.
  `scala/lib/`: package `agentsandbox.lib`, the general helpers, one topic per file.
- `packages/`: `agent-sandbox.nix` (the program), `scala-native.nix` (how a Scala
  Native program builds), `nono/` (nono with a patch, under Apache-2.0).
- `tests/`: the flake's checks, with a NixOS VM test (`vm.nix`, `vm.py`).
- `.github/workflows/`: CI, which evaluates the flake with each kind of Nix and builds
  the binary cache on GitHub Pages. It does not build or run the checks.

## Rules

- This repository is public. No personal data (names of machines, paths of a
  person's home, networks), and no secret in any file or in the Nix store.
- The sandbox's security comes first. Each domain, request, path or command that the
  agent gets is a way out: add one only for a reason, with a comment that says why.
  Prefer `readOnly` and `allow` to `any` (`nix/module/lib.nix`).
- Do not copy values that the code holds (ports, sizes, versions, timeouts) into docs,
  comments, option descriptions or this file, nor how long a test takes. Name the file
  or the option instead, and put the reason for a value in a comment next to it. Do not
  describe a module again in this file: its header comment and `docs/` are the
  description.
- Find mistakes at evaluation time, not on the user's machine. Give an option the most
  precise type (`types.enum`, `ints.between`, a submodule, `strMatching`), not `str` or
  `anything`. Put a rule between options in `assertions` (in the module:
  `programs.agent-sandbox.assertions`). A Nix function that is not an option checks its
  arguments with `nix/lib/checks.nix` (`checkArgs`): Nix does not check them, and a
  wrong value often goes into JSON, a unit or a name without an error. In a function
  that makes a module, use `checks.assertions`, not `assert`: an `assert` on a value
  from `config` causes an infinite recursion. Then try a wrong value and see the
  evaluation fail (`tests/default.nix`, `wrong`).
- The module does not use Home Manager, NixOS or nix-darwin options:
  `nix/home-manager.nix` connects it. The check `standalone` keeps it so.
- A path of the user's home in the settings is `~` or `~/<path>`
  (`nix/module/home-paths.nix`): the commands put the home in place of `~` when they
  start.
- No duplication: a helper that two files need goes into `nix/lib/` or
  `scala/lib/`, written generally. Before you write a helper, search these folders for
  one that does the same.
- In every language, put a blank line before an entry (an attribute, a field, a
  definition, a statement, a `case`, a list item) that has a comment above it or that
  is longer than one line. Short entries without a comment stay together. The blank
  line shows where each comment stops. Do not put a blank line after an opening
  bracket, nor in an expression that continues on the next line (after `with x;`,
  `assert ...;` or an infix operator, before `++`, `//`, `.method`, `else`). Format Nix
  with `nixfmt`.
- Write all prose (comments, option descriptions, messages, `--help`, docs, commit
  messages) in Simplified Technical English: short sentences, one meaning per word,
  active voice, no semicolons. Do not change a string that a test or other code
  matches on.
- Keep `README.md` and `docs/` in sync when you change how things work.
- Do not run builds, evaluations, or tests when you only changed comments, prose, or
  docs. Also skip them when a pure Nix refactor leaves the target derivation path
  (`drvPath`) unchanged.

## Scala

- Parse, don't validate. Every command line goes through decline (`Cli.parse`), never
  matched by hand. An argument with a known set of values is a `Choice`
  (`scala/lib/Cli.scala`, no metavar given), and its choices are in the script's
  `spec`, so that Tab completion (`scala/lib/Completion.scala`) offers them.
- No raw `Int`/`String`/`Boolean` in signatures, fields or tuples: a yantl newtype
  (`scala/lib/Semantic.scala`: `TextNewtype`/`IntNewtype`), a library's own type, or an
  enum for a mode. Raw values only at a boundary (a library's signature, a parser's
  input), wrapped or unwrapped there. Immutable, no `var`s, effects in `IO`.
- Enforce value invariants (maximum length, format, range) in a validated yantl newtype
  (`Newtype.ValidatedOf`, such as `UnixSocketPath`). Take that newtype in the
  signature. Do not check the invariant or fail silently inside the function that uses
  the value.
- Always use exhaustive pattern matching on enums and sealed traits. Do not compare
  values with `==` or use a wildcard `case _ =>` on a closed type. When you add a new
  case, the compiler catches every place that needs an update.
- Values that go together are a case class with named fields, not a tuple: no nested
  tuples (`(A, (B, C))`), no `_1`/`_2`. A tuple is only a short-lived pair that the
  next line takes apart (`val (a, b) = ...`).
- Expected failures are values: `ScriptT[A]` (`EitherT[IO, ScriptError, A]`,
  `scala/lib/Script.scala`: `fail`, `orFail`, `exit`, `.reported`, `.failMessage`,
  ...). A thrown exception is a bug. Write in direct style, `async[ScriptT] { ... }`
  with `.await`. A file needs `import _root_.cps.*` and `import
  _root_.cps.monads.catsEffect.given`, and outside `agentsandbox.lib` also `import
  agentsandbox.lib.given`.
  Where the macro cannot do it, use an `EitherT` for-comprehension. Never `async` over
  an `Iterator` (`.toVector` first).
- Messages are `msg"..."` (ending with a period). Rendering is a `Show`: `show"..."`,
  never `s"..."`. Both process escapes, also in triple quotes: a regex's `\.` throws at
  runtime. Write `\\.` or `[.]`. `Secret` has no `Show` on purpose.
- `Console[IO]` is the one in `scala/lib/Output.scala`: it puts the time before each
  line that goes to a terminal. Text that is not a log line (help, data for a pipe or
  for the user to copy) goes through `Output.plain`.
- A parameter or a case class field whose name and type do not tell its meaning gets a
  `@param <name>` line in the Scaladoc: what it holds, and when it is empty or `None`.
- `IO.blocking` holds only the call that blocks (a system call, a file operation). Do
  not wait in it. A loop that polls, or a wait for some time, is an `IO` loop with
  `IO.sleep`, never `Thread.sleep`. Read the clock (`Deadline.now`, `fromNow`) in `IO`
  too.
- Scala Native: JVM-only APIs (`System.console`, `sun.misc.Signal`, Java's
  `sys.props`) do not link or are not set. Use `scala.scalanative.posix`/`libc` or a
  program. Start processes only through `Proc`.
- The compiler has `-Werror` with `-Wnonunit-statement` and `-Wvalue-discard`
  (`project.scala`): a deliberate discard says `: Unit`, or `val _ =` inside `async`.
- Never make a directory with the name `test/`: scala-cli takes it for test sources.
- After a change to the dependencies, update `depsHash` in
  `packages/agent-sandbox.nix` (the build says the new hash).

## Checking changes

- `nix flake check -L`: everything, with the VM test on Linux.
- Pass `-L` to `nix flake check` and `nix build` for VM tests so the live log shows.
  If a VM test runs slow, stop and check its boot log and command timings at once.
  Look for causes such as QEMU without KVM (TCG) or a slow command in a loop. Do not
  wait passively.
- `scala-cli compile .`: the program.
- A build that compiles `scala/` together with other sources (the build of an editor
  in a repository that contains this one) can pass when the program alone fails: the
  other files give imports and types. `nix build .#agent-sandbox` (also in `nix flake
  check`) compiles `scala/` alone. Run it before you say that a Scala change compiles.
- `nix build .#default`: the commands with the default settings.
