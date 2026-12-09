// The filter of the SFTP packets of one copy with scp (agent-host-command): between scp
// in the sandbox (the client) and `ssh -s <host> sftp` outside it (the server). The
// user allowed one copy (`ScpRequest`), and the filter lets through only the requests
// of that copy, also when the agent speaks SFTP itself and not through scp.
//
// - The client starts with INIT. The filter holds the answer VERSION (without the
//   server's extensions: no EXTENDED request) until it knows the path of the copy on
//   the host: the server resolves it (REALPATH, links too). For an upload, the filter
//   also asks whether that path is a directory (STAT). Then the copy has its scope: the
//   paths that it can use.
// - A request with a path: the filter refuses a path with a `..` part. The server
//   resolves the path (REALPATH, or of its directory for a file that does not exist
//   yet), and the filter sends the request with the resolved path only when it is in
//   the scope. Thus a link on the host cannot take the copy out of its scope.
// - A request with a handle: only a handle of this copy, and only what the direction
//   allows (READ of a file opened for a download, WRITE and FSETSTAT of a file opened
//   for an upload, READDIR of a directory).
// - REMOVE, RMDIR, RENAME, SYMLINK, READLINK, SETSTAT, EXTENDED and unknown requests:
//   refused.
// A refused request gets the answer STATUS "permission denied". The filter gives each
// request that it sends its own ID, and gives the answer the client's ID back: its own
// requests (REALPATH, STAT) and the client's then cannot have the same ID.
// See docs/agent-sandbox.md.
package agentsandbox.lib

import cats.syntax.all.*
import scodec.bits.ByteVector

/** What the copy can do on the host.
  *
  * @param target
  *   The path of the copy on the host, as the server reads it.
  * @param name
  *   For an upload: the name of the local file or directory. scp puts it into `target`
  *   with this name when `target` is a directory. None for a download.
  */
final case class ScpPlan(
    direction: ScpDirection,
    recursion: ScpRecursion,
    preserve: ScpPreserve,
    target: SftpPath,
    name: Option[SftpPath]
)

object ScpPlan:
  def of(request: ScpRequest): ScpPlan =
    val name = request.direction match
      case ScpDirection.Upload => Some(SftpPath(request.local.last))

      case ScpDirection.Download => None
    ScpPlan(request.direction, request.recursion, request.preserve, request.remote.sftp, name)

/** The paths on the host that the copy can use, resolved by the server.
  *
  * @param exact
  *   Only these paths.
  * @param trees
  *   These paths and all paths in them.
  */
final case class SftpScope(exact: Vector[SftpPath], trees: Vector[SftpPath]):
  def covers(path: SftpPath): Boolean =
    val p = path.unwrap
    exact.contains(path) || trees.exists(t => p == t.unwrap || p.startsWith(if t.unwrap == "/" then "/" else show"$t/"))

object SftpScope:
  /** No path: the path of the copy is not on the host. */
  val empty: SftpScope = SftpScope(Vector.empty, Vector.empty)

  /** The scope of `plan` with its target resolved to `target`.
    *
    * @param isDirectory
    *   Whether `target` is a directory on the host now. scp then puts an upload into it.
    */
  def of(plan: ScpPlan, target: SftpPath, isDirectory: Boolean): SftpScope =
    val tree = plan.recursion.isRecursive
    (plan.direction, plan.name) match
      case (ScpDirection.Upload, Some(name)) if isDirectory =>
        val inside = SftpFilter.join(target, name)
        if tree then SftpScope(Vector(target), Vector(inside)) else SftpScope(Vector(target, inside), Vector.empty)

      case (ScpDirection.Upload, _) | (ScpDirection.Download, _) =>
        if tree then SftpScope(Vector.empty, Vector(target)) else SftpScope(Vector(target), Vector.empty)

/** What a handle of the copy is. */
enum HandleKind:
  /** A file opened to read: a download. */
  case ReadFile

  /** A file opened to write: an upload. */
  case WriteFile

  case Directory

/** A request with a path that the filter lets through after the server resolved the
  * path.
  */
enum PathOp:
  case Open

  case Stat

  case Lstat

  case Opendir

  case Mkdir

  case Realpath

/** A request with a handle that the filter can let through. */
enum HandleOp:
  case Close

  case Read

  case Write

  case Fstat

  case Fsetstat

  case Readdir

/** What the filter does with a packet type from the client. */
enum ClientPacket:
  case Init

  case ByPath(op: PathOp)

  case ByHandle(op: HandleOp)

  /** Never: it can change or remove a file, or it is not a request of version 3. */
  case Refused

object ClientPacket:
  def of(kind: SftpKind): ClientPacket = kind match
    case SftpKind.Init => Init

    case SftpKind.Open => ByPath(PathOp.Open)

    case SftpKind.Stat => ByPath(PathOp.Stat)

    case SftpKind.Lstat => ByPath(PathOp.Lstat)

    case SftpKind.Opendir => ByPath(PathOp.Opendir)

    case SftpKind.Mkdir => ByPath(PathOp.Mkdir)

    case SftpKind.Realpath => ByPath(PathOp.Realpath)

    case SftpKind.Close => ByHandle(HandleOp.Close)

    case SftpKind.Read => ByHandle(HandleOp.Read)

    case SftpKind.Write => ByHandle(HandleOp.Write)

    case SftpKind.Fstat => ByHandle(HandleOp.Fstat)

    case SftpKind.Fsetstat => ByHandle(HandleOp.Fsetstat)

    case SftpKind.Readdir => ByHandle(HandleOp.Readdir)

    case SftpKind.Setstat | SftpKind.Remove | SftpKind.Rmdir | SftpKind.Rename | SftpKind.Readlink |
        SftpKind.Symlink | SftpKind.Extended | SftpKind.Version | SftpKind.Status | SftpKind.Handle |
        SftpKind.Data | SftpKind.Name | SftpKind.Attrs | SftpKind.ExtendedReply | SftpKind.Unknown(_) =>
      Refused

/** What the filter reads in an answer of the server. */
enum ServerAnswer:
  /** NAME: the answer to REALPATH. */
  case Name

  /** HANDLE: the answer to OPEN and OPENDIR. */
  case Handle

  /** ATTRS: the answer to STAT. */
  case Attrs

  /** STATUS, DATA and the others: the filter passes them on as they are. */
  case Other

object ServerAnswer:
  def of(kind: SftpKind): ServerAnswer = kind match
    case SftpKind.Name => Name

    case SftpKind.Handle => Handle

    case SftpKind.Attrs => Attrs

    case SftpKind.Init | SftpKind.Version | SftpKind.Open | SftpKind.Close | SftpKind.Read | SftpKind.Write |
        SftpKind.Lstat | SftpKind.Fstat | SftpKind.Setstat | SftpKind.Fsetstat | SftpKind.Opendir |
        SftpKind.Readdir | SftpKind.Remove | SftpKind.Mkdir | SftpKind.Rmdir | SftpKind.Realpath | SftpKind.Stat |
        SftpKind.Rename | SftpKind.Readlink | SftpKind.Symlink | SftpKind.Status | SftpKind.Data |
        SftpKind.Extended | SftpKind.ExtendedReply | SftpKind.Unknown(_) =>
      Other

/** Which path the filter asked the server to resolve. */
enum ResolveStep:
  /** The path itself. */
  case Whole

  /** The directory of the path, because the path does not exist (yet). */
  case Parent(name: SftpPath)

/** A request of the client with a path, which waits for the server to resolve its path.
  *
  * @param path
  *   The path of `body` without `.` and empty parts.
  */
final case class Held(kind: SftpKind, op: PathOp, body: PathBody, path: SftpPath)

/** A request that the filter sent, by the ID that it gave it. */
enum Pending:
  /** A request of the client: the answer goes to the client with `client`.
    *
    * @param opens
    *   What the handle of a HANDLE answer is. None: the request opens nothing.
    */
  case Passed(client: RequestId, opens: Option[HandleKind])

  /** The filter's REALPATH for `held`. */
  case Resolving(held: Held, step: ResolveStep)

  /** The filter's REALPATH of the copy's path, at the start. */
  case Target(step: ResolveStep)

  /** The filter's STAT of the resolved path of an upload, at the start. */
  case TargetStat(target: SftpPath)

/** Where the transfer is. */
enum Phase:
  /** The client sends INIT first. */
  case AwaitInit

  /** The server answers VERSION. */
  case AwaitVersion

  /** The filter holds `version` for the client until the scope is known. */
  case Starting(version: SftpFrame)

  case Running(scope: SftpScope)

/** A packet that the filter sends, or the end of the transfer. */
enum SftpOut:
  case ToServer(frame: SftpFrame)

  case ToClient(frame: SftpFrame)

  /** The transfer stops: the client or the server does not speak SFTP as it must. */
  case Stop(why: Message)

/** The filter after a packet, and what it sends. */
final case class SftpStep(filter: SftpFilter, out: Vector[SftpOut])

/** The state of the filter.
  *
  * @param next
  *   The ID of the next request that the filter sends to the server.
  * @param pending
  *   The requests that the server did not answer yet, by the filter's ID.
  * @param handles
  *   The open handles of the copy.
  */
final case class SftpFilter(
    plan: ScpPlan,
    phase: Phase,
    next: RequestId,
    pending: Map[RequestId, Pending],
    handles: Map[SftpHandle, HandleKind]
):
  private def step(out: SftpOut*): SftpStep = SftpStep(this, out.toVector)

  private def stop(why: Message): SftpStep = step(SftpOut.Stop(why))

  /** The step of `out`, or a stop when it failed. */
  private def orStop(out: Either[Message, SftpStep]): SftpStep = out.fold(stop, identity)

  /** Sends `frame` with the body `body` to the server, under a new ID, for `pending`. */
  private def send(kind: SftpKind, rest: RequestId => Either[Message, ByteVector], waiting: Pending): Either[Message, SftpStep] =
    rest(next).map(body =>
      SftpStep(
        copy(next = RequestId(next.unwrap + 1), pending = pending + (next -> waiting)),
        Vector(SftpOut.ToServer(SftpFrame(kind, body)))
      )
    )

  /** Sends a request of the filter with a path (REALPATH, STAT). */
  private def ask(kind: SftpKind, path: SftpPath, waiting: Pending): Either[Message, SftpStep] =
    send(kind, id => Sftp.encode(Sftp.pathBody, PathBody(id, path, ByteVector.empty)), waiting)

  /** The answer "permission denied" to the request `id` of the client. */
  private def deny(id: RequestId, why: Message): Either[Message, SftpStep] =
    Sftp
      .frameOf(SftpKind.Status, Sftp.statusBody, StatusBody(id, StatusCode.permissionDenied, StatusText(why.unwrap), StatusText("")))
      .map(f => step(SftpOut.ToClient(f)))

  /** A packet from the client. */
  def fromClient(frame: SftpFrame): SftpStep = (phase, ClientPacket.of(frame.kind)) match
    case (Phase.AwaitInit, ClientPacket.Init) =>
      // Version 3, without the client's extensions.
      orStop(
        Sftp
          .frameOf(SftpKind.Init, Sftp.versionBody, VersionBody(SftpVersion.three, ByteVector.empty))
          .map(f => SftpStep(copy(phase = Phase.AwaitVersion), Vector(SftpOut.ToServer(f))))
      )

    case (Phase.AwaitInit, ClientPacket.ByPath(_) | ClientPacket.ByHandle(_) | ClientPacket.Refused) =>
      stop(msg"The client did not start with INIT.")

    case (Phase.AwaitVersion | Phase.Starting(_), _) => stop(msg"The client sent a request before the answer VERSION.")

    case (Phase.Running(_), ClientPacket.Init) => stop(msg"The client sent INIT again.")

    case (Phase.Running(_), ClientPacket.Refused) =>
      orStop(Sftp.decode(Sftp.withId, frame.body).flatMap(r => deny(r.id, msg"The sandbox refuses ${frame.kind.toString} in a copy with scp.")))

    case (Phase.Running(_), ClientPacket.ByHandle(op)) =>
      orStop(Sftp.decode(Sftp.handleBody, frame.body).flatMap(byHandle(frame.kind, op, _)))

    case (Phase.Running(_), ClientPacket.ByPath(op)) =>
      orStop(Sftp.decode(Sftp.pathBody, frame.body).flatMap(byPath(frame.kind, op, _)))

  /** Whether the copy can do `op` on a handle of `kind`, with the rest of the request
    * `rest` (the attributes of FSETSTAT).
    */
  private def handleAllowed(op: HandleOp, kind: HandleKind, rest: ByteVector): Either[Message, Unit] =
    (op, kind) match
      case (HandleOp.Close | HandleOp.Fstat, _) => Right(())

      case (HandleOp.Read, HandleKind.ReadFile) | (HandleOp.Write, HandleKind.WriteFile) |
          (HandleOp.Readdir, HandleKind.Directory) =>
        Right(())

      case (HandleOp.Fsetstat, HandleKind.WriteFile) =>
        plan.preserve match
          case ScpPreserve.Default => Left(msg"The copy does not keep the times and the mode (scp -p).")

          case ScpPreserve.Preserve =>
            Sftp.attrsHead(rest).flatMap(a =>
              Either.cond(
                a.flags.within(Vector(AttrFlags.permissions, AttrFlags.times)),
                (),
                msg"scp -p sets only the mode and the times of a file."
              )
            )

      case (HandleOp.Read | HandleOp.Write | HandleOp.Readdir | HandleOp.Fsetstat, _) =>
        Left(msg"The handle is not open for ${op.toString}.")

  private def byHandle(kind: SftpKind, op: HandleOp, body: HandleBody): Either[Message, SftpStep] =
    handles.get(body.handle) match
      case None => deny(body.id, msg"The handle is not of this copy.")

      case Some(handleKind) =>
        handleAllowed(op, handleKind, body.rest) match
          case Left(why) => deny(body.id, why)

          case Right(()) =>
            val open = op match
              case HandleOp.Close => handles - body.handle

              case HandleOp.Read | HandleOp.Write | HandleOp.Fstat | HandleOp.Fsetstat | HandleOp.Readdir => handles
            copy(handles = open).send(
              kind,
              id => Sftp.encode(Sftp.handleBody, body.copy(id = id)),
              Pending.Passed(body.id, None)
            )

  /** What a request `op` with the rest `rest` opens, when the copy can do it. */
  private def pathAllowed(op: PathOp, rest: ByteVector): Either[Message, Option[HandleKind]] =
    val tree = plan.recursion.isRecursive
    (op, plan.direction) match
      case (PathOp.Stat | PathOp.Lstat | PathOp.Realpath, _) => Right(None)

      case (PathOp.Open, ScpDirection.Download) =>
        Sftp.decode(Sftp.openRest, rest).flatMap(o =>
          Either.cond(
            o.flags.has(OpenFlags.read) && o.flags.within(Vector(OpenFlags.read)),
            Some(HandleKind.ReadFile),
            msg"A download opens a file only to read it."
          )
        )

      case (PathOp.Open, ScpDirection.Upload) =>
        Sftp.decode(Sftp.openRest, rest).flatMap(o =>
          Either.cond(
            o.flags.has(OpenFlags.write) &&
              o.flags.within(Vector(OpenFlags.write, OpenFlags.create, OpenFlags.truncate, OpenFlags.exclusive)),
            Some(HandleKind.WriteFile),
            msg"An upload opens a file only to write it."
          )
        )

      case (PathOp.Opendir, ScpDirection.Download) =>
        Either.cond(tree, Some(HandleKind.Directory), msg"Only a copy of a directory (scp -r) reads a directory.")

      case (PathOp.Mkdir, ScpDirection.Upload) =>
        Either.cond(tree, None, msg"Only a copy of a directory (scp -r) makes a directory.")

      case (PathOp.Opendir, ScpDirection.Upload) => Left(msg"An upload does not read a directory on the host.")

      case (PathOp.Mkdir, ScpDirection.Download) => Left(msg"A download does not make a directory on the host.")

  private def byPath(kind: SftpKind, op: PathOp, body: PathBody): Either[Message, SftpStep] =
    (pathAllowed(op, body.rest), SftpFilter.normalize(body.path)) match
      case (Left(why), _) => deny(body.id, why)

      case (Right(_), None) => deny(body.id, msg"The path ${body.path} has a .. part.")

      case (Right(_), Some(path)) =>
        ask(SftpKind.Realpath, path, Pending.Resolving(Held(kind, op, body, path), ResolveStep.Whole))

  /** A packet from the server. */
  def fromServer(frame: SftpFrame): SftpStep = (phase, frame.kind) match
    case (Phase.AwaitVersion, SftpKind.Version) =>
      // The client gets version 3 without the server's extensions: they would need
      // EXTENDED requests, which the filter refuses.
      orStop(
        for
          _ <- Sftp.decode(Sftp.versionBody, frame.body)
          version <- Sftp.frameOf(SftpKind.Version, Sftp.versionBody, VersionBody(SftpVersion.three, ByteVector.empty))
          sent <- copy(phase = Phase.Starting(version)).ask(SftpKind.Realpath, plan.target, Pending.Target(ResolveStep.Whole))
        yield sent
      )

    case (Phase.AwaitInit | Phase.AwaitVersion | Phase.Starting(_) | Phase.Running(_), SftpKind.Version) =>
      stop(msg"The server sent VERSION again.")

    case (Phase.AwaitInit | Phase.AwaitVersion, _) => stop(msg"The server answered before VERSION.")

    case (Phase.Starting(_) | Phase.Running(_), _) =>
      orStop(Sftp.decode(Sftp.withId, frame.body).flatMap { answer =>
        pending.get(answer.id) match
          case None => Left(msg"The server answered a request that the filter did not send.")

          case Some(p) => copy(pending = pending - answer.id).answered(p, frame, answer)
      })

  /** The resolved path in a NAME answer, or None for another answer (a STATUS: the path
    * does not exist).
    */
  private def resolved(frame: SftpFrame, step: ResolveStep): Either[Message, Option[SftpPath]] =
    ServerAnswer.of(frame.kind) match
      case ServerAnswer.Name =>
        Sftp.decode(Sftp.nameHead, frame.body).map { n =>
          step match
            case ResolveStep.Whole => Some(n.first)

            case ResolveStep.Parent(name) => Some(SftpFilter.join(n.first, name))
        }

      case ServerAnswer.Handle | ServerAnswer.Attrs | ServerAnswer.Other => Right(None)

  /** Starts the transfer with `scope`: the client gets the held VERSION. */
  private def run(scope: SftpScope): Either[Message, SftpStep] = phase match
    case Phase.Starting(version) => Right(SftpStep(copy(phase = Phase.Running(scope)), Vector(SftpOut.ToClient(version))))

    case Phase.AwaitInit | Phase.AwaitVersion | Phase.Running(_) => Left(msg"The filter resolved the path of the copy twice.")

  private def answered(p: Pending, frame: SftpFrame, answer: WithId): Either[Message, SftpStep] = p match
    case Pending.Passed(client, opens) =>
      val withHandle = (opens, ServerAnswer.of(frame.kind)) match
        case (Some(kind), ServerAnswer.Handle) =>
          Sftp.decode(Sftp.handleBody, frame.body).map(h => copy(handles = handles + (h.handle -> kind)))

        case (None, _) | (Some(_), ServerAnswer.Name | ServerAnswer.Attrs | ServerAnswer.Other) => Right(this)
      for
        f <- withHandle
        body <- Sftp.encode(Sftp.withId, WithId(client, answer.rest))
      yield SftpStep(f, Vector(SftpOut.ToClient(SftpFrame(frame.kind, body))))

    case Pending.Resolving(held, step) =>
      (phase, resolved(frame, step)) match
        case (_, Left(why)) => Left(why)

        case (Phase.Running(scope), Right(Some(path))) =>
          if !scope.covers(path) then deny(held.body.id, msg"The path ${held.body.path} is not in the copy that the user allowed.")
          else
            val opens = pathAllowed(held.op, held.body.rest).toOption.flatten
            send(
              held.kind,
              id => Sftp.encode(Sftp.pathBody, held.body.copy(id = id, path = path)),
              Pending.Passed(held.body.id, opens)
            )

        case (Phase.Running(_), Right(None)) =>
          (step, SftpFilter.parent(held.path)) match
            case (ResolveStep.Whole, Some((dir, name))) =>
              ask(SftpKind.Realpath, dir, Pending.Resolving(held, ResolveStep.Parent(name)))

            case (ResolveStep.Whole, None) | (ResolveStep.Parent(_), _) =>
              deny(held.body.id, msg"The path ${held.body.path} is not on the host.")

        case (Phase.AwaitInit | Phase.AwaitVersion | Phase.Starting(_), Right(_)) =>
          Left(msg"The filter resolved a path of the client before the start.")

    case Pending.Target(step) =>
      (resolved(frame, step), step, plan.direction) match
        case (Left(why), _, _) => Left(why)

        case (Right(Some(target)), _, ScpDirection.Download) => run(SftpScope.of(plan, target, isDirectory = false))

        case (Right(Some(target)), _, ScpDirection.Upload) => ask(SftpKind.Stat, target, Pending.TargetStat(target))

        case (Right(None), ResolveStep.Whole, ScpDirection.Upload) =>
          SftpFilter.normalize(plan.target).flatMap(SftpFilter.parent) match
            case Some((dir, name)) => ask(SftpKind.Realpath, dir, Pending.Target(ResolveStep.Parent(name)))

            case None => run(SftpScope.empty)

        // The path is not on the host: each request of the client fails.
        case (Right(None), ResolveStep.Whole, ScpDirection.Download) | (Right(None), ResolveStep.Parent(_), _) =>
          run(SftpScope.empty)

    case Pending.TargetStat(target) =>
      val isDirectory = ServerAnswer.of(frame.kind) match
        case ServerAnswer.Attrs => Sftp.attrsHead(answer.rest).map(_.mode.exists(_.isDirectory))

        case ServerAnswer.Name | ServerAnswer.Handle | ServerAnswer.Other => Right(false)
      isDirectory.flatMap(dir => run(SftpScope.of(plan, target, dir)))

object SftpFilter:
  /** The filter at the start of the copy of `plan`. */
  def start(plan: ScpPlan): SftpFilter = SftpFilter(plan, Phase.AwaitInit, RequestId(1), Map.empty, Map.empty)

  /** `path` without empty and `.` parts. None when it has a `..` part. */
  def normalize(path: SftpPath): Option[SftpPath] =
    val text = path.unwrap
    val parts = text.split('/').toVector.filter(p => p.nonEmpty && p != ".")
    Option.unless(parts.contains(".."))(
      if text.startsWith("/") then SftpPath("/" + parts.mkString("/"))
      else if parts.isEmpty then SftpPath(".")
      else SftpPath(parts.mkString("/"))
    )

  /** The directory and the name of the normalized `path`. None for `.` and `/`. */
  def parent(path: SftpPath): Option[(SftpPath, SftpPath)] =
    val text = path.unwrap
    val parts = text.split('/').toVector.filter(_.nonEmpty)
    parts.lastOption.filter(_ != ".").map { name =>
      val dir =
        if text.startsWith("/") then "/" + parts.init.mkString("/")
        else if parts.size == 1 then "."
        else parts.init.mkString("/")
      (SftpPath(dir), SftpPath(name))
    }

  /** The path `name` in the directory `dir`. */
  def join(dir: SftpPath, name: SftpPath): SftpPath =
    if dir.unwrap.endsWith("/") then SftpPath(dir.unwrap + name.unwrap) else SftpPath(show"$dir/$name")
