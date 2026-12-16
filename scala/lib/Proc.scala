// Running commands.
package agentsandbox.lib

import cats.Show
import cats.effect.{ExitCode, IO, Resource}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given
import scala.concurrent.duration.*
import scala.scalanative.libc.signal as libc
import scala.scalanative.posix.{errno, fcntl, signal, stdlib, unistd}
import scala.scalanative.posix.sys.wait as posixWait
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scodec.bits.ByteVector
import yantl.Newtype

/** A POSIX process ID. */
object Pid extends IntNewtype
type Pid = Pid.Type

/** A process's exit status: 0 is success. */
object ExitStatus extends IntNewtype:
  val success: ExitStatus = ExitStatus(0)

  extension (status: ExitStatus)
    def isSuccess: Boolean = status == success

    /** This program's exit code, the same number. */
    def toExitCode: ExitCode = ExitCode(status.unwrap)
type ExitStatus = ExitStatus.Type

/** What a process printed to its stdout, as bash's `$(...)` has it (trailing newlines
  * dropped, unless [[Newlines.Kept]]).
  */
object Stdout extends TextNewtype
type Stdout = Stdout.Type

/** A line a process printed. */
object OutputLine extends TextNewtype
type OutputLine = OutputLine.Type

/** A command line as its words, the program first (no shell). */
object CommandWords extends Newtype.WithoutValidationOf[Vector[String]]:
  /** As a JSON array of strings, e.g. a command in a settings file. */
  given upickle.default.ReadWriter[Type] = upickle.default.readwriter[Vector[String]].bimap(_.unwrap, apply)

  /** The shells that a [[summary]] shows by the name of their script. */
  private val shells: Set[String] = Set("sh", "bash", "dash", "zsh")

  extension (words: CommandWords)
    /** The command, short, for a person to read. `sh -c <script> <name> <args>` shows
      * as `<name> <args>`: the script's `$0` is its name. A word with more than one
      * line shows as `<N lines>`.
      */
    def summary: CommandSummary =
      val shown = words.unwrap match
        case Vector(shell, "-c", _, name, args*) if shells.contains(shell.split('/').last) => name +: args.toVector
        case other => other

      CommandSummary(shown.map { word =>
        if word.contains('\n') then show"<${word.linesIterator.size} lines>"
        else CommandLine.of(word).unwrap
      }.mkString(" "))
type CommandWords = CommandWords.Type

/** A command for a person to read, not for a shell to run ([[CommandWords.summary]]). */
object CommandSummary extends TextNewtype
type CommandSummary = CommandSummary.Type

/** A non-absolute entry in a `PATH` environment variable (for example `.`, `bin`, or
  * empty).
  */
object RelativePathEntry extends TextNewtype
type RelativePathEntry = RelativePathEntry.Type

/** One entry of a `PATH` environment variable. */
enum PathEntry:
  /** An absolute directory path. */
  case Absolute(path: os.Path)

  /** An absolute directory path with resolved symbolic links. */
  case Resolved(path: RealPath)

  /** A relative or empty entry (kept as given). */
  case Relative(entry: RelativePathEntry)

  /** Resolves symbolic links when this entry is an existing absolute path. Keeps the
    * entry unchanged otherwise.
    */
  def resolve: IO[PathEntry] = this match
    case PathEntry.Absolute(path) =>
      Files.realPath(path).map {
        case Some(real) => PathEntry.Resolved(real)
        case None       => this
      }

    case PathEntry.Resolved(_) | PathEntry.Relative(_) => IO.pure(this)

object PathEntry:
  given Show[PathEntry] = Show.show {
    case PathEntry.Absolute(path)  => path.toString
    case PathEntry.Resolved(path)  => path.unwrap.toString
    case PathEntry.Relative(entry) => entry.unwrap
  }

  /** Parses one `PATH` entry. Entries that start with `/` become [[Absolute]]. Other
    * entries become [[Relative]].
    */
  def parse(raw: String): PathEntry =
    if raw.startsWith("/") then PathEntry.Absolute(os.Path(raw))
    else PathEntry.Relative(RelativePathEntry(raw))

/** A `PATH` environment variable as its ordered list of entries. */
object PathEnv extends Newtype.WithoutValidationOf[Vector[PathEntry]]:
  given Show[Type] = Show.show(_.unwrap.map(_.show).mkString(":"))

  /** Splits a colon-separated `PATH` value into entries. */
  def parse(raw: String): PathEnv =
    PathEnv(raw.split(":", -1).toVector.map(PathEntry.parse))

  extension (pathEnv: PathEnv)
    /** Resolves symbolic links in every existing absolute entry and removes duplicate
      * entries.
      */
    def resolve: IO[PathEnv] =
      pathEnv.unwrap.traverse(_.resolve).map(entries => PathEnv(entries.distinct))

    /** The program `program` in the first absolute entry that has it as a file that
      * can run, as a shell finds a command. None: no absolute entry has it.
      */
    def find(program: os.SubPath): IO[Option[os.Path]] =
      val candidates = pathEnv.unwrap.flatMap {
        case PathEntry.Absolute(dir) => Some(dir / program)
        case PathEntry.Resolved(dir) => Some(dir.unwrap / program)
        case PathEntry.Relative(_)   => None
      }

      candidates.findM(file => IO.blocking(os.isFile(file) && file.toIO.canExecute))
type PathEnv = PathEnv.Type

/** Environment variables a process gets on top of this one's. */
object Env extends Newtype.WithoutValidationOf[Map[String, String]]:
  val empty: Env = Env(Map.empty)

  extension (env: Env)
    /** The variables as `NAME=value` words for env(1), sorted by name. */
    def assignments: Vector[CliWord] = env.unwrap.toVector.sortBy(_._1).map((n, v) => CliWord(show"$n=$v"))

    /** The `PATH` variable from `env`, or from the current process environment when `env`
      * does not set it.
      */
    def pathEnv: IO[Option[PathEnv]] =
      IO(env.unwrap.get("PATH").orElse(sys.env.get("PATH")).map(PathEnv.parse))

    /** A copy of `env` with `PATH` set to `path`. */
    def withPath(path: PathEnv): Env =
      Env(env.unwrap + ("PATH" -> path.show))

  // Variables that `take` removed from C's environment. `System.getenv()` caches the
  // initial environment, so `ProcessBuilder` (used by `os.proc.spawn`) passes them
  // unless `env` maps them to `null`.
  private val unsetVars: java.util.concurrent.atomic.AtomicReference[Set[String]] =
    java.util.concurrent.atomic.AtomicReference(Set.empty)

  private[lib] def forSpawn(env: Env): Map[String, String] =
    unsetVars.get().iterator.map(_ -> (null: String)).toMap ++ env.unwrap

  /** The value of `variable` in this process, which this then unsets: the processes that
    * this one starts do not get it. None: it is not set.
    */
  def take(variable: EnvVar): IO[Option[String]] = IO {
    val value = Zone.acquire { implicit z =>
      val name = toCString(variable.unwrap)
      val raw = Option(stdlib.getenv(name)).map(fromCString(_))
      val _ = stdlib.unsetenv(name)
      raw
    }
    val _ = unsetVars.updateAndGet(_ + variable.unwrap)
    value
  }
type Env = Env.Type

/** Where a process's stderr goes when its stdout is read. */
enum Stderr:
  /** To the terminal (this program's stderr). */
  case Terminal
  /** Into the output, with stdout (bash's `2>&1`). */
  case IntoOutput

/** Whether the trailing newlines of a process's output are kept. */
enum Newlines:
  /** Dropped, as bash's `$(...)` does. */
  case Dropped
  /** Kept, e.g. for a file's content. */
  case Kept

object Proc:

  /** Waits for `proc` to exit and returns its exit status. Uses `onExit()` so it does
    * not block a thread.
    */
  private def waitFor(proc: os.SubProcess): IO[ExitStatus] =
    IO.async[ExitStatus] { cb =>
      IO {
        val _ = proc.wrapped.onExit().whenComplete { (done, err) =>
          cb(if err == null then Right(ExitStatus(done.exitValue())) else Left(err))
        }
        Some(IO.unit)
      }
    }

  /** Runs `proc` and returns its exit status. Its output goes where `stdout`/`stderr`
    * say (the terminal by default). Canceling (e.g. Ctrl-C) kills it.
    */
  def status(
      proc: os.proc,
      cwd: os.Path,
      stdout: os.ProcessOutput = os.Inherit,
      stderr: os.ProcessOutput = os.Inherit,
      env: Env = Env.empty,
      stdin: os.ProcessInput = os.Inherit
  ): IO[ExitStatus] =
    spawned(proc, cwd, stdin, stdout, stderr, env).use(waitFor)

  /** Runs `proc` with `stdin` as its input, returning its exit status and its output
    * (trailing newlines dropped, unless `newlines` says they are kept). Its stderr goes
    * where `stderr` says.
    */
  def output(
      proc: os.proc,
      cwd: os.Path,
      stdin: os.ProcessInput = os.Inherit,
      stderr: Stderr = Stderr.Terminal,
      env: Env = Env.empty,
      newlines: Newlines = Newlines.Dropped
  ): IO[(ExitStatus, Stdout)] =
    outputBytes(proc, cwd, stdin, stderr, env).map((status, bytes) =>
      val out = String(bytes.toArray, "UTF-8")
      (status, Stdout(if newlines == Newlines.Kept then out else dropNewlines(out)))
    )

  /** As [[output]], with the output as bytes: for a program that writes binary data. */
  def outputBytes(
      proc: os.proc,
      cwd: os.Path,
      stdin: os.ProcessInput = os.Inherit,
      stderr: Stderr = Stderr.Terminal,
      env: Env = Env.empty
  ): IO[(ExitStatus, ByteVector)] =
    spawned(proc, cwd, stdin, os.Pipe, if stderr == Stderr.IntoOutput then os.Pipe else os.Inherit, env, stderr)
      .use { p =>
        untilEnded(p)(IO.blocking(ByteVector(p.stdout.readAllBytes()))).flatMap(out => waitFor(p).tupleRight(out))
      }

  /** Starts `proc` with pipes for stdin and stdout, runs `body` with it (killing
    * `proc` on cancel so a blocking read unblocks on Scala Native), closes stdin, and
    * waits for `proc` to exit.
    */
  def interact[A](
      proc: os.proc,
      cwd: os.Path,
      stderr: Stderr = Stderr.Terminal,
      env: Env = Env.empty
  )(body: os.SubProcess => IO[A]): IO[(ExitStatus, A)] =
    spawned(proc, cwd, os.Pipe, os.Pipe, if stderr == Stderr.IntoOutput then os.Pipe else os.Inherit, env, stderr)
      .use { p =>
        untilEnded(p) {
          for
            result <- body(p)
            _ <- IO.blocking(p.stdin.close()).attempt
            status <- waitFor(p)
          yield (status, result)
        }
      }

  /** As [[output]], but `proc`'s stderr goes into `filter`'s stdin (bash's `proc 2>
    * >(filter)`), and `filter`'s own output goes to the terminal. Returns when both have
    * ended. Canceling kills both. `filterEnv` is added to `filter`'s environment.
    */
  def outputThrough(
      proc: os.proc,
      filter: os.proc,
      cwd: os.Path,
      filterEnv: Env = Env.empty
  ): IO[(ExitStatus, Stdout)] =
    spawned(proc, cwd, os.Inherit, os.Pipe, os.Pipe, Env.empty)
      .flatMap(p => spawned(filter, cwd, p.stderr.wrapped, os.Inherit, os.Inherit, filterEnv).tupleLeft(p))
      .use { (p, f) =>
        untilEnded(p, f)(IO.blocking(String(p.stdout.readAllBytes(), "UTF-8"))).flatMap(out =>
          (waitFor(p), waitFor(f)).mapN((status, _) => (status, Stdout(dropNewlines(out))))
        )
      }

  /** Runs `wait` (blocking: it reads `procs`' output and waits for them to end) on a
    * fiber of its own. When canceled, it first kills `procs`, which ends the reads and
    * waits, then cancels the fiber. Scala Native cannot interrupt a read blocked in
    * native code. An interrupt of the read instead (`IO.interruptible`) waited until the
    * processes ended by themselves and never got to the release that kills them.
    */
  private def untilEnded[A](procs: os.SubProcess*)(wait: IO[A]): IO[A] =
    wait.start.flatMap(fiber =>
      fiber
        .joinWith(IO.canceled *> IO.never)
        .onCancel(IO.blocking(procs.foreach(p => if p.isAlive() then p.destroy())) *> fiber.cancel)
    )

  private def dropNewlines(out: String): String = out.reverse.dropWhile(_ == '\n').reverse

  /** As [[output]], failing with `error` (given the output) unless it exits 0. */
  def outputOr(
      proc: os.proc,
      cwd: os.Path,
      stdin: os.ProcessInput = os.Inherit,
      stderr: Stderr = Stderr.Terminal,
      env: Env = Env.empty
  )(error: Stdout => Message): ScriptT[Stdout] = async[ScriptT] {
    output(proc, cwd, stdin, stderr, env).await match
      case (status, out) if status.isSuccess => out
      case (_, out)                          => fail[Stdout](error(out)).await
  }

  /** As [[outputOr]], failing with "`<command>` failed.". */
  def capture(proc: os.proc, cwd: os.Path, env: Env = Env.empty): ScriptT[Stdout] =
    outputOr(proc, cwd, env = env)(_ => msg"`${render(proc)}` failed.")

  /** The command line, for messages. */
  def render(proc: os.proc): CommandLine = CommandLine.of(proc)

  /** Starts `proc` as a managed resource. Canceling (for example Ctrl-C) kills it. Uses
    * `destroyOnExit = false` so `Resource.make` owns the child process instead of a
    * shutdown hook.
    */
  private def spawned(
      proc: os.proc,
      cwd: os.Path,
      stdin: os.ProcessInput,
      stdout: os.ProcessOutput,
      stderr: os.ProcessOutput,
      env: Env,
      merge: Stderr = Stderr.Terminal
  ): Resource[IO, os.SubProcess] =
    Resource.make(
      spawnOnOwnThread(
        proc.spawn(
          cwd = cwd,
          env = Env.forSpawn(env),
          stdin = stdin,
          stdout = stdout,
          stderr = stderr,
          mergeErrIntoOut = merge == Stderr.IntoOutput,
          destroyOnExit = false
        )
      )
    )(p => IO.blocking(if p.isAlive() then p.destroy()))

  /** Starts a child with `spawn` on a new thread, which then waits until the child
    * exits.
    *
    * A child that sets a parent-death signal (`prctl(PR_SET_PDEATHSIG)`, such as
    * `bwrap --die-with-parent`) gets it when the thread that forked it ends, not when
    * this process ends. A thread of the blocking pool of cats-effect ends after some
    * time without work, thus it killed a child that was still running. The thread is a
    * daemon: this program can end before the child.
    */
  private def spawnOnOwnThread(spawn: => os.SubProcess): IO[os.SubProcess] =
    IO.async_[os.SubProcess] { cb =>
      val thread = Thread(() =>
        Either.catchNonFatal(spawn) match
          case Right(p) =>
            cb(Right(p))
            val _ = p.waitFor()

          case Left(err) => cb(Left(err))
      )
      thread.setDaemon(true)
      thread.start()
    }

  /** As [[status]], failing unless it exits 0. */
  def succeed(proc: os.proc, cwd: os.Path): ScriptT[Unit] =
    succeedOr(proc, cwd)(status => msg"`${render(proc)}` exited with $status.")

  /** As [[status]], failing with `error` (given the exit status) unless it exits 0. */
  def succeedOr(proc: os.proc, cwd: os.Path, env: Env = Env.empty, stdin: os.ProcessInput = os.Inherit)(
      error: ExitStatus => Message
  ): ScriptT[Unit] = async[ScriptT] {
    val code = status(proc, cwd, env = env, stdin = stdin).await
    failUnless(code.isSuccess)(error(code)).await
  }

  /** As [[status]], for an interactive program. It gives the program the terminal as
    * bash's `exec` would: Ctrl-C goes to the program (e.g. a Python shell's
    * KeyboardInterrupt), so it does not end this script and leave the program
    * behind. Ctrl-C is back to normal when the program exits.
    */
  def foreground(proc: os.proc, cwd: os.Path, env: Env = Env.empty): IO[ExitStatus] =
    spawned(proc, cwd, os.Inherit, os.Inherit, os.Inherit, env).use { p =>
      // Ignore SIGINT only after spawn: POSIX resets caught handlers to SIG_DFL across
      // exec, whereas SIG_IGN stays ignored in the child and its subprocesses.
      Resource
        .make(IO(libc.signal(libc.SIGINT, libc.SIG_IGN)))(previous =>
          IO(libc.signal(libc.SIGINT, previous)).void
        )
        .surround(waitFor(p))
    }

  /** Starts `proc` in the background (its output goes to the terminal) and does not
    * wait for it. The caller ends it (`destroy()`) or lets it run. It is not killed
    * when this program ends.
    */
  def background(proc: os.proc, cwd: os.Path): IO[os.SubProcess] =
    spawnOnOwnThread(
      proc.spawn(
        cwd = cwd,
        env = Env.forSpawn(Env.empty),
        stdin = os.Inherit,
        stdout = os.Inherit,
        stderr = os.Inherit,
        destroyOnExit = false
      )
    )

  /** Runs `proc` until it ends and returns its exit status. Each line of its stdout
    * goes to `f` as it comes, and its stderr goes to the terminal. Canceling kills it.
    */
  def eachLine(proc: os.proc, cwd: os.Path)(f: OutputLine => IO[Unit]): IO[ExitStatus] =
    spawned(proc, cwd, os.Inherit, os.Pipe, os.Inherit, Env.empty).use { p =>
      def loop: IO[Unit] =
        IO.blocking(Option(p.stdout.readLine())).flatMap {
          case Some(line) => f(OutputLine(line)) >> loop
          case None       => IO.unit
        }
      // When canceled (e.g. SIGTERM), it kills the process, which ends the read.
      untilEnded(p)(loop) >> waitFor(p)
    }

  /** Runs `proc` until it ends and returns its exit status and what `f` made of its
    * stderr. Each line of its stderr goes to the terminal (this program's stderr, as it
    * is). Then it goes to `f`, with what `f` made of the lines before it (at first,
    * `init`). Its stdout goes where `stdout` says (the terminal by default). Canceling
    * kills it.
    */
  def foldStderr[S](proc: os.proc, cwd: os.Path, stdout: os.ProcessOutput = os.Inherit)(init: S)(
      f: (S, OutputLine) => S
  ): IO[(ExitStatus, S)] =
    foldStderrWith(proc, cwd, stdout)(init)((state, line) => Output.plain.errorln(line.unwrap).as(f(state, line)))

  /** Runs `proc` until it ends and returns its exit status and the lines of its stderr.
    * The lines do not go to the terminal: the caller shows them when it wants, for
    * example after the process ended, so that the logs of processes that run at the
    * same time do not mix. Its stdout goes where `stdout` says. Canceling kills it.
    */
  def stderrLines(proc: os.proc, cwd: os.Path, stdout: os.ProcessOutput = os.Inherit): IO[(ExitStatus, Vector[OutputLine])] =
    foldStderrWith(proc, cwd, stdout)(Vector.empty[OutputLine])((lines, line) => IO.pure(lines :+ line))

  /** As [[foldStderr]], with an effect `f` for each line, and without the terminal. */
  private def foldStderrWith[S](proc: os.proc, cwd: os.Path, stdout: os.ProcessOutput)(init: S)(
      f: (S, OutputLine) => IO[S]
  ): IO[(ExitStatus, S)] =
    spawned(proc, cwd, os.Inherit, stdout, os.Pipe, Env.empty).use { p =>
      def loop(state: S): IO[S] =
        IO.blocking(Option(p.stderr.readLine())).flatMap {
          case Some(line) => f(state, OutputLine(line)).flatMap(loop)
          case None       => IO.pure(state)
        }
      // When canceled (e.g. SIGTERM), it kills the process, which ends the read.
      untilEnded(p)(loop(init)).flatMap(state => waitFor(p).map(status => (status, state)))
    }

  /** Replaces this program with `command` (execvp, as bash's `exec`: the same
    * process, terminal and PATH lookup), in `cwd` if given, with `env` added to this
    * process's environment. It flushes stdout and stderr first. It returns only when
    * that fails.
    */
  def exec(command: CommandWords, cwd: Option[os.Path] = None, env: Env = Env.empty): ScriptT[Nothing] = async[ScriptT] {
    IO.blocking(execvp(command.unwrap, cwd, env)).await
    fail[Nothing](msg"could not run ${command.unwrap.headOption.getOrElse("")}.").await
  }

  private def execvp(words: Vector[String], cwd: Option[os.Path], env: Env): Unit =
    System.out.flush()
    System.err.flush()

    Zone.acquire { implicit z =>
      val envOk = env.unwrap.forall((name, value) => stdlib.setenv(toCString(name), toCString(value), 1) == 0)
      val chdirOk = envOk && cwd.forall(dir => unistd.chdir(toCString(dir.toString)) == 0)

      if chdirOk then
        val argv = alloc[CString](words.size + 1)
        words.zipWithIndex.foreach((word, i) => argv(i) = toCString(word))
        argv(words.size) = null
        val _ = unistd.execvp(argv(0), argv)
    }

  /** Starts the wrapper that started this program (nix/lib/scripts-command.nix sets
    * `SCRIPTS_COMMAND`) again, as root through sudo with `args`. sudo asks for the
    * password itself. See [[exec]].
    */
  def execSelfWithSudo(args: CliArgs): ScriptT[Nothing] = async[ScriptT] {
    val self = IO(sys.env.get("SCRIPTS_COMMAND").filter(_.nonEmpty)).await

    self match
      case Some(command) => exec(CommandWords("sudo" +: command +: args.unwrap.toVector)).await
      case None          => fail[Nothing](msg"run it with sudo.").await
  }

  /** Runs `proc` with its output into `dest`, through a temporary file next to it, so
    * a failure leaves `dest` as it was. Returns whether it succeeded (exited 0).
    */
  def intoFile(
      dest: os.Path,
      proc: os.proc,
      cwd: os.Path,
      stdin: os.ProcessInput = os.Inherit,
      stderr: os.ProcessOutput = os.Inherit
  ): IO[Boolean] =
    val tmp = dest / os.up / show"${dest.last}.tmp"

    status(proc, cwd, tmp, stderr, stdin = stdin).flatMap { code =>
      if code.isSuccess then IO.blocking(os.move.over(tmp, dest)).as(true)
      else IO.blocking(os.remove(tmp)).as(false)
    }

  /** Starts `proc` as a managed child process and kills it when the resource closes. */
  def running(
      proc: os.proc,
      cwd: os.Path,
      stdin: os.ProcessInput = os.Inherit,
      stdout: os.ProcessOutput = os.Inherit,
      stderr: os.ProcessOutput = os.Inherit,
      env: Env = Env.empty
  ): Resource[IO, os.SubProcess] =
    spawned(proc, cwd, stdin, stdout, stderr, env)

  /** Starts `command` detached in its own session (`setsid`), with stdin from `input`
    * and stdout and stderr appended to `logFile`. Returns the child's PID (also its
    * process group ID).
    *
    * @param unset
    *   Environment variables to remove in the child before applying `env`.
    * @param input
    *   The file that the child reads as its stdin.
    * @param errorLog
    *   The file that gets the child's stderr. None: `logFile` gets it.
    */
  def spawnDetached(
      command: CommandWords,
      cwd: os.Path,
      logFile: os.Path,
      env: Env = Env.empty,
      unset: Vector[EnvVar] = Vector.empty,
      input: os.Path = os.root / "dev" / "null",
      errorLog: Option[os.Path] = None
  ): IO[Pid] =
    IO.blocking {
      os.makeDir.all(logFile / os.up, perms = "rwx------")
      System.out.flush()
      System.err.flush()
      Zone.acquire { implicit z =>
        val words = command.unwrap
        val argv = alloc[CString](words.size + 1)
        words.zipWithIndex.foreach((word, i) => argv(i) = toCString(word))
        argv(words.size) = null
        val unsetNames = unset.map(v => toCString(v.unwrap))
        val envPairs = env.unwrap.toVector.map((k, v) => (toCString(k), toCString(v)))
        val cwdC = toCString(cwd.toString)
        val inputC = toCString(input.toString)
        val logC = toCString(logFile.toString)
        val errorC = errorLog.map(f => toCString(f.toString))
        val pid = unistd.fork()
        if pid < 0 then throw java.io.IOException(show"fork failed with errno ${errno.errno}")
        else if pid == 0 then
          val _ = unistd.setsid()
          val inFd = fcntl.open(inputC, fcntl.O_RDONLY, 0.toUInt)
          if inFd >= 0 then
            val _ = unistd.dup2(inFd, 0)
            if inFd > 2 then { val _ = unistd.close(inFd) }
          val outFd = fcntl.open(logC, fcntl.O_WRONLY | fcntl.O_CREAT | fcntl.O_APPEND, 0x180.toUInt)
          if outFd >= 0 then
            val _ = unistd.dup2(outFd, 1)
            if errorC.isEmpty then { val _ = unistd.dup2(outFd, 2) }
            if outFd > 2 then { val _ = unistd.close(outFd) }
          errorC.foreach { file =>
            val errFd = fcntl.open(file, fcntl.O_WRONLY | fcntl.O_CREAT | fcntl.O_APPEND, 0x180.toUInt)
            if errFd >= 0 then
              val _ = unistd.dup2(errFd, 2)
              if errFd > 2 then { val _ = unistd.close(errFd) }
          }
          val unsetOk = unsetNames.forall(stdlib.unsetenv(_) == 0)
          val envOk = unsetOk && envPairs.forall((k, v) => stdlib.setenv(k, v, 1) == 0)
          if envOk && unistd.chdir(cwdC) == 0 then
            val _ = unistd.execvp(argv(0), argv)
          unistd._exit(127)
          Pid(0)
        else Pid(pid)
      }
    }
      // Until the child calls setsid(), its process group does not exist: a check of the
      // group (`isProcessGroupAlive`) finds it dead, and `stopProcessGroup` stops nothing.
      // Thus the PID is a process group ID only after this wait.
      .flatTap(pid => IO(sessionWait.fromNow).flatMap(awaitSession(pid, _)))

  /** The longest time that `spawnDetached` waits for the child's setsid(). The child
    * calls it right after fork(), thus this is only a limit for a stuck system.
    */
  private val sessionWait: FiniteDuration = 5.seconds

  /** Waits until `pid` leads its own session (it called setsid()), or until `deadline`. */
  private def awaitSession(pid: Pid, deadline: Deadline): IO[Unit] =
    IO((unistd.getsid(pid.unwrap) == pid.unwrap, deadline.hasTimeLeft())).flatMap {
      case (true, _) | (false, false) => IO.unit

      case (false, true) => IO.sleep(1.millis) >> awaitSession(pid, deadline)
    }

  /** Whether any process in process group `pgid` is still alive. When the group's
    * leader is a child of this process (`spawnDetached`) and it exited, this reaps it
    * first: a zombie still counts as a member of its group.
    */
  def isProcessGroupAlive(pgid: Pid): IO[Boolean] =
    if pgid.unwrap <= 1 then IO.pure(false)
    else
      reapExited(pgid) >> IO.blocking {
        signal.kill(-pgid.unwrap, 0) == 0 || errno.errno != errno.ESRCH
      }

  /** The exit status of `pid`, a child of this process, when it ended, without waiting:
    * its exit code, or 128 and the number of the signal that ended it (as a shell
    * says). It collects the status: a second call finds none. None: it still runs, or
    * it is not a child of this process.
    */
  def endedChild(pid: Pid): IO[Option[ExitStatus]] = IO {
    Zone.acquire { implicit z =>
      val status = alloc[CInt]()
      if posixWait.waitpid(pid.unwrap, status, posixWait.WNOHANG) != pid.unwrap then None
      else if posixWait.WIFEXITED(!status) then Some(ExitStatus(posixWait.WEXITSTATUS(!status)))
      else Some(ExitStatus(128 + posixWait.WTERMSIG(!status)))
    }
  }

  /** Whether a process with the ID `pid` exists. The system can give the ID of a
    * process that ended to a new process, thus use it only for a process that runs
    * for long, while it can still run.
    */
  def isAlive(pid: Pid): IO[Boolean] =
    if pid.unwrap <= 1 then IO.pure(false)
    else IO.blocking(signal.kill(pid.unwrap, 0) == 0 || errno.errno != errno.ESRCH)

  /** Collects the exit status of `pid` when it is a child of this process that exited,
    * without waiting. For another process, it does nothing (waitpid() fails with
    * ECHILD).
    */
  private def reapExited(pid: Pid): IO[Unit] =
    IO { val _ = posixWait.waitpid(pid.unwrap, null, posixWait.WNOHANG) }

  /** Sends SIGTERM to process group `pgid`, waits up to `waitSeconds` for it to exit,
    * then sends SIGKILL if any process remains.
    */
  def stopProcessGroup(pgid: Pid, waitSeconds: Seconds): IO[Unit] =
    if pgid.unwrap <= 1 then IO.unit
    else
      IO.blocking { val _ = signal.kill(-pgid.unwrap, signal.SIGTERM) } >> {
        val steps = waitSeconds.unwrap * 10
        def waitLoop(left: Int): IO[Unit] =
          isProcessGroupAlive(pgid).flatMap {
            case false => IO.unit

            case true if left <= 0 => IO.blocking { val _ = signal.kill(-pgid.unwrap, signal.SIGKILL) }

            case true => IO.sleep(100.millis) >> waitLoop(left - 1)
          }
        waitLoop(steps)
      }

  /** Discards a command's output. */
  val devNull: os.ProcessOutput = os.Path("/dev/null")
