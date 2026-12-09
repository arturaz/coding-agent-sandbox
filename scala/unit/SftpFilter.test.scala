// Unit tests of the filter of scp's SFTP packets (scala/lib/SftpFilter.scala): the
// client (scp in the sandbox) and the server (the SFTP server of the host) are packets
// that the tests make. Each test checks what the filter sends to each side.
package agentsandbox.lib

import scodec.Codec
import scodec.bits.ByteVector
import weaver.*

object SftpFilterTest extends FunSuite:

  private def frame[A](kind: SftpKind, codec: Codec[A], value: A): SftpFrame =
    Sftp.frameOf(kind, codec, value).fold(why => throw IllegalStateException(why.unwrap), identity)

  private def pathFrame(kind: SftpKind, id: Long, path: String, rest: ByteVector = ByteVector.empty): SftpFrame =
    frame(kind, Sftp.pathBody, PathBody(RequestId(id), SftpPath(path), rest))

  private def handleFrame(kind: SftpKind, id: Long, handle: String, rest: ByteVector = ByteVector.empty): SftpFrame =
    frame(kind, Sftp.handleBody, HandleBody(RequestId(id), SftpHandle(ByteVector(handle.getBytes("UTF-8"))), rest))

  private def withId(kind: SftpKind, id: Long, rest: ByteVector): SftpFrame =
    frame(kind, Sftp.withId, WithId(RequestId(id), rest))

  private def version(extensions: ByteVector): SftpFrame =
    frame(SftpKind.Version, Sftp.versionBody, VersionBody(SftpVersion.three, extensions))

  private val init: SftpFrame = frame(SftpKind.Init, Sftp.versionBody, VersionBody(SftpVersion.three, ByteVector.empty))

  /** A NAME answer with one name: its long name and its attributes are empty. */
  private def name(id: Long, path: String): SftpFrame =
    frame(SftpKind.Name, Sftp.nameHead, NameHead(RequestId(id), NameCount(1), SftpPath(path), ByteVector.low(8)))

  private def status(id: Long, code: StatusCode): SftpFrame =
    frame(SftpKind.Status, Sftp.statusBody, StatusBody(RequestId(id), code, StatusText(""), StatusText("")))

  /** Attributes with only a mode. */
  private def attrs(id: Long, mode: Long): SftpFrame =
    withId(SftpKind.Attrs, id, ByteVector.fromInt(0x04) ++ ByteVector.fromInt(mode.toInt))

  private val directory = 0x41edL

  private def openFlags(flags: OpenFlags): ByteVector =
    ByteVector.fromInt(flags.unwrap.toInt) ++ ByteVector.low(4)

  private def plan(
      direction: ScpDirection,
      recursion: ScpRecursion = ScpRecursion.Single,
      preserve: ScpPreserve = ScpPreserve.Default,
      target: String = "dir/a.txt",
      name: Option[String] = None
  ): ScpPlan = ScpPlan(direction, recursion, preserve, SftpPath(target), name.map(SftpPath(_)))

  /** The filter after the start: INIT, VERSION (with an extension), the REALPATH of the
    * target answered with `resolved`, and for an upload the STAT answered with `stat`.
    */
  private def started(p: ScpPlan, resolved: String, stat: SftpFrame => SftpFrame = s => s): (SftpFilter, Vector[SftpOut]) =
    val s1 = SftpFilter.start(p).fromClient(init)
    val s2 = s1.filter.fromServer(version(ByteVector(0, 0, 0, 1, 'x'.toByte, 0, 0, 0, 0)))
    val s3 = s2.filter.fromServer(name(1, resolved))
    p.direction match
      case ScpDirection.Download => (s3.filter, s1.out ++ s2.out ++ s3.out)

      case ScpDirection.Upload =>
        val s4 = s3.filter.fromServer(stat(status(2, StatusCode.failure)))
        (s4.filter, s1.out ++ s2.out ++ s3.out ++ s4.out)

  /** Whether `out` is the answer "permission denied" to the request `id`. */
  private def denied(out: Vector[SftpOut], id: Long): Boolean = out match
    case Vector(SftpOut.ToClient(f)) =>
      Sftp.decode(Sftp.statusBody, f.body).exists(s => s.id == RequestId(id) && s.code == StatusCode.permissionDenied)

    case _ => false

  /** Sends the request of the client, and answers the filter's REALPATH with
    * `resolved`. The step after the answer.
    */
  private def resolvedAs(filter: SftpFilter, request: SftpFrame, resolved: String): SftpStep =
    val asked = filter.fromClient(request)
    asked.out match
      case Vector(SftpOut.ToServer(f)) if f.kind == SftpKind.Realpath =>
        val id = Sftp.decode(Sftp.withId, f.body).map(_.id.unwrap).getOrElse(-1L)
        asked.filter.fromServer(name(id, resolved))

      case other => SftpStep(asked.filter, other)

  /** The request that the filter sends to the server, when it sends one. */
  private def toServer(step: SftpStep): Option[SftpFrame] = step.out match
    case Vector(SftpOut.ToServer(f)) => Some(f)

    case _ => None

  test("the client gets VERSION without the server's extensions, after the path of the copy is resolved") {
    val (_, out) = started(plan(ScpDirection.Download), "/home/u/dir/a.txt")
    val realpath = out.collect { case SftpOut.ToServer(f) if f.kind == SftpKind.Realpath => f }
    val toClient = out.collect { case SftpOut.ToClient(f) => f }
    expect(realpath.flatMap(f => Sftp.decode(Sftp.pathBody, f.body).toOption).map(_.path) == Vector(SftpPath("dir/a.txt"))) and
      expect(toClient == Vector(version(ByteVector.empty)))
  }

  test("a request before VERSION stops the copy") {
    val s = SftpFilter.start(plan(ScpDirection.Download)).fromClient(init).filter.fromClient(pathFrame(SftpKind.Stat, 3, "x"))
    expect(s.out.exists { case SftpOut.Stop(_) => true; case _ => false })
  }

  test("a download reads the file of the copy, and the answers get the client's IDs") {
    val (f, _) = started(plan(ScpDirection.Download), "/home/u/dir/a.txt")
    val open = resolvedAs(f, pathFrame(SftpKind.Open, 7, "dir/a.txt", openFlags(OpenFlags.read)), "/home/u/dir/a.txt")
    val sent = toServer(open).flatMap(fr => Sftp.decode(Sftp.pathBody, fr.body).toOption)
    val serverId = sent.map(_.id.unwrap).getOrElse(-1L)
    val handle = open.filter.fromServer(handleFrame(SftpKind.Handle, serverId, "h1"))
    val read = handle.filter.fromClient(handleFrame(SftpKind.Read, 8, "h1", ByteVector.low(12)))
    val write = handle.filter.fromClient(handleFrame(SftpKind.Write, 9, "h1", ByteVector.low(12)))
    val back = handle.out.collect { case SftpOut.ToClient(fr) => Sftp.decode(Sftp.handleBody, fr.body).toOption.map(_.id) }
    expect(sent.map(_.path) == Some(SftpPath("/home/u/dir/a.txt"))) and
      expect(back == Vector(Some(RequestId(7)))) and
      expect(toServer(read).exists(_.kind == SftpKind.Read)) and
      expect(denied(write.out, 9))
  }

  test("a download does not open a file to write it") {
    val (f, _) = started(plan(ScpDirection.Download), "/home/u/dir/a.txt")
    val s = f.fromClient(pathFrame(SftpKind.Open, 7, "dir/a.txt", openFlags(OpenFlags(OpenFlags.read.unwrap | OpenFlags.write.unwrap))))
    expect(denied(s.out, 7))
  }

  test("REMOVE, RMDIR, RENAME, SYMLINK, READLINK, SETSTAT and EXTENDED never go through") {
    val (f, _) = started(plan(ScpDirection.Upload, ScpRecursion.Recursive, name = Some("a.txt")), "/home/u/dir/a.txt")
    val kinds = Vector(SftpKind.Remove, SftpKind.Rmdir, SftpKind.Rename, SftpKind.Symlink, SftpKind.Readlink, SftpKind.Setstat, SftpKind.Extended)
    kinds.zipWithIndex.foldLeft(success) { case (all, (kind, i)) =>
      all and expect(denied(f.fromClient(pathFrame(kind, 20L + i, "dir/a.txt")).out, 20L + i))
    }
  }

  test("a path with a .. part fails at once") {
    val (f, _) = started(plan(ScpDirection.Download, ScpRecursion.Recursive), "/home/u/dir")
    expect(denied(f.fromClient(pathFrame(SftpKind.Stat, 7, "dir/../.ssh/id_ed25519")).out, 7))
  }

  test("a path that the server resolves out of the copy (a link) fails") {
    val (f, _) = started(plan(ScpDirection.Download, ScpRecursion.Recursive), "/home/u/dir")
    val s = resolvedAs(f, pathFrame(SftpKind.Open, 7, "dir/link", openFlags(OpenFlags.read)), "/etc/shadow")
    expect(denied(s.out, 7))
  }

  test("a download of one file does not read a directory, a download with -r reads its tree") {
    val (single, _) = started(plan(ScpDirection.Download), "/home/u/dir")
    val (tree, _) = started(plan(ScpDirection.Download, ScpRecursion.Recursive), "/home/u/dir")
    val inside = resolvedAs(tree, pathFrame(SftpKind.Opendir, 8, "dir/sub"), "/home/u/dir/sub")
    val beside = resolvedAs(tree, pathFrame(SftpKind.Stat, 9, "dir2"), "/home/u/dir2")
    expect(denied(single.fromClient(pathFrame(SftpKind.Opendir, 7, "dir")).out, 7)) and
      expect(toServer(inside).exists(_.kind == SftpKind.Opendir)) and
      expect(denied(beside.out, 9))
  }

  test("an upload into a directory writes only the file with the local name") {
    val (f, _) = started(
      plan(ScpDirection.Upload, target = "in", name = Some("a.txt")),
      "/home/u/in",
      _ => attrs(2, directory)
    )
    val flags = openFlags(OpenFlags(OpenFlags.write.unwrap | OpenFlags.create.unwrap | OpenFlags.truncate.unwrap))
    val ok = resolvedAs(f, pathFrame(SftpKind.Open, 7, "in/a.txt", flags), "/home/u/in/a.txt")
    val other = resolvedAs(f, pathFrame(SftpKind.Open, 8, "in/.bashrc", flags), "/home/u/in/.bashrc")
    val read = resolvedAs(f, pathFrame(SftpKind.Open, 9, "in/a.txt", openFlags(OpenFlags.read)), "/home/u/in/a.txt")
    val mkdir = f.fromClient(pathFrame(SftpKind.Mkdir, 10, "in/a.txt", ByteVector.low(4)))
    expect(toServer(ok).exists(_.kind == SftpKind.Open)) and
      expect(denied(other.out, 8)) and
      expect(denied(read.out, 9)) and
      expect(denied(mkdir.out, 10))
  }

  test("an upload to a new file resolves its directory") {
    val (f, out) = started(plan(ScpDirection.Upload, target = "in/new.txt", name = Some("a.txt")), "/home/u/in/new.txt")
    val stat = out.collect { case SftpOut.ToServer(fr) if fr.kind == SftpKind.Stat => fr }
    // The server cannot resolve the new file: the filter resolves its directory.
    val asked = f.fromClient(pathFrame(SftpKind.Open, 7, "in/new.txt", openFlags(OpenFlags.write)))
    val realpathId = asked.out.collect { case SftpOut.ToServer(fr) => Sftp.decode(Sftp.withId, fr.body).map(_.id.unwrap).getOrElse(-1L) }
    val parent = asked.filter.fromServer(status(realpathId.headOption.getOrElse(-1L), StatusCode.failure))
    val parentPath = parent.out.collect { case SftpOut.ToServer(fr) => Sftp.decode(Sftp.pathBody, fr.body).toOption.map(_.path) }
    val parentId = parent.out.collect { case SftpOut.ToServer(fr) => Sftp.decode(Sftp.withId, fr.body).map(_.id.unwrap).getOrElse(-1L) }
    val opened = parent.filter.fromServer(name(parentId.headOption.getOrElse(-1L), "/home/u/in"))
    val openedPath = toServer(opened).flatMap(fr => Sftp.decode(Sftp.pathBody, fr.body).toOption).map(_.path)
    expect(stat.size == 1) and
      expect(parentPath == Vector(Some(SftpPath("in")))) and
      expect(openedPath == Some(SftpPath("/home/u/in/new.txt")))
  }

  test("FSETSTAT sets only the mode and the times, and only with -p") {
    def opened(preserve: ScpPreserve): SftpFilter =
      val (f, _) = started(plan(ScpDirection.Upload, preserve = preserve, target = "a.txt", name = Some("a.txt")), "/home/u/a.txt")
      val open = resolvedAs(f, pathFrame(SftpKind.Open, 7, "a.txt", openFlags(OpenFlags.write)), "/home/u/a.txt")
      val id = toServer(open).flatMap(fr => Sftp.decode(Sftp.withId, fr.body).toOption).map(_.id.unwrap).getOrElse(-1L)
      open.filter.fromServer(handleFrame(SftpKind.Handle, id, "h")).filter
    val modeAndTimes = ByteVector.fromInt(0x0c) ++ ByteVector.low(12)
    val owner = ByteVector.fromInt(0x02) ++ ByteVector.low(8)
    expect(denied(opened(ScpPreserve.Default).fromClient(handleFrame(SftpKind.Fsetstat, 8, "h", modeAndTimes)).out, 8)) and
      expect(toServer(opened(ScpPreserve.Preserve).fromClient(handleFrame(SftpKind.Fsetstat, 8, "h", modeAndTimes))).isDefined) and
      expect(denied(opened(ScpPreserve.Preserve).fromClient(handleFrame(SftpKind.Fsetstat, 9, "h", owner)).out, 9))
  }

  test("a handle that the copy did not open fails") {
    val (f, _) = started(plan(ScpDirection.Download), "/home/u/dir/a.txt")
    expect(denied(f.fromClient(handleFrame(SftpKind.Read, 7, "other", ByteVector.low(12))).out, 7))
  }

  test("an answer to a request that the filter did not send stops the copy") {
    val (f, _) = started(plan(ScpDirection.Download), "/home/u/dir/a.txt")
    expect(f.fromServer(status(99, StatusCode.ok)).out.exists { case SftpOut.Stop(_) => true; case _ => false })
  }

  test("the scope of a file that is not on the host is empty") {
    val s1 = SftpFilter.start(plan(ScpDirection.Download)).fromClient(init)
    val s2 = s1.filter.fromServer(version(ByteVector.empty))
    val s3 = s2.filter.fromServer(status(1, StatusCode.failure))
    val stat = resolvedAs(s3.filter, pathFrame(SftpKind.Stat, 7, "dir/a.txt"), "/home/u/dir/a.txt")
    expect(denied(stat.out, 7))
  }

  test("a packet of more than the limit fails to decode") {
    val long = ByteVector.fromInt((Sftp.maxLength + 1).toInt) ++ ByteVector(1)
    expect(Sftp.frame.decode(long.bits).isFailure)
  }

  test("normalize and parent") {
    expect(SftpFilter.normalize(SftpPath("a/./b//c")) == Some(SftpPath("a/b/c"))) and
      expect(SftpFilter.normalize(SftpPath("/a/../b")) == None) and
      expect(SftpFilter.normalize(SftpPath("./")) == Some(SftpPath("."))) and
      expect(SftpFilter.parent(SftpPath("/x")) == Some((SftpPath("/"), SftpPath("x")))) and
      expect(SftpFilter.parent(SftpPath("x")) == Some((SftpPath("."), SftpPath("x")))) and
      expect(SftpFilter.parent(SftpPath(".")) == None) and
      expect(SftpFilter.join(SftpPath("/"), SftpPath("x")) == SftpPath("/x"))
  }
