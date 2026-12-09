// What the sandbox of a mode gives the agent, exactly (`accessOf` in
// nix/module/sandbox.nix): the paths, the domains, the TCP servers, the commands that
// run outside the sandbox, and the other ways out. agent-mode's `--details` shows it to
// the user. agent-sandbox gives it to the agent (`SessionInstructions`).
package agentsandbox.lib

import cats.syntax.all.*

/** A path, or a short text in place of one ("the project"), that a mode gives. */
object Place extends TextNewtype
type Place = Place.Type

/** A TCP server that the agent reaches: `<host>:<port>`. */
object TcpServer extends TextNewtype
type TcpServer = TcpServer.Type

/** A command that runs outside the sandbox (nix/module/host-commands.nix).
  *
  * @param verbs
  *   The first arguments that the agent can give (systemctl's `status`). None: the
  *   rule allows other first arguments.
  */
final case class HostCommandAccess(name: CommandName, verbs: Option[Vector[CliWord]]) derives upickle.default.Reader

/** A titled list of what the sandbox gives. */
final case class AccessSection(title: Noun, entries: Vector[Help])

/** What the sandbox of a mode gives the agent (`accessOf` in sandbox.nix).
  *
  * @param hidden
  *   The paths that show as empty (on macOS, that the agent cannot read).
  * @param domains
  *   The domains that the proxy lets through. None: all domains.
  * @param other
  *   The other ways out of the sandbox: the Nix daemon, the login pages, forwarded
  *   ports, the dialogs.
  */
final case class SandboxAccess(
    readWrite: Vector[Place],
    readOnly: PlaceGroups,
    hidden: Vector[Place],
    domains: Option[Vector[DomainAccess]],
    tcp: Vector[TcpServer],
    hostCommands: Vector[HostCommandAccess],
    other: PlaceGroups
) derives upickle.default.Reader:

  /** The lists, without the empty ones, with what the session adds (`adds`) at the end.
    * `more` goes at the end of the other ways out. In the texts, "you" is the user.
    */
  def sections(more: Vector[Place], adds: SessionAdds): Vector[AccessSection] =
    val network = domains match
      case None => Vector(Help("all domains"))

      case Some(all) =>
        all.map(d => Help(show"${d.domain}: ${d.endpoints.map(e => show"${e.method} ${e.path}").mkString(", ")}"))
    val commands = hostCommands.map(c => Help(c.verbs.fold(c.name.show)(v => show"${c.name}: ${v.mkString(", ")}")))
    def places(ps: Vector[Place]): Vector[Help] = ps.map(p => Help(p.unwrap))
    Vector(
      AccessSection(Noun("Read-write"), places(readWrite)),
      AccessSection(Noun("Read-only"), places(readOnly.places)),
      AccessSection(Noun("Hidden (empty)"), places(hidden)),
      AccessSection(Noun("Network, through nono's proxy (HTTP and HTTPS only)"), network),
      AccessSection(Noun("TCP servers"), tcp.map(t => Help(t.unwrap))),
      AccessSection(Noun("Commands that run outside the sandbox, as you"), commands),
      AccessSection(Noun("Other ways out of the sandbox"), places(other.places ++ more)),
      adds.section
    ).filter(_.entries.nonEmpty)

/** What one session adds to its mode, from the options of `<agent>-mode`.
  *
  * @param dirs
  *   The directories of `--ro` and `--rw` (and in the sandbox, of the saved directory
  *   rules).
  * @param remote
  *   The hosts of `--ssh-linux`, `--ssh-macos` and `--scp`.
  * @param worker
  *   The worker of `--worker`. None: no worker.
  */
final case class SessionAdds(dirs: Vector[ExtraDir], remote: RemoteHosts, worker: Option[WorkerName]):

  /** The list of what the session adds. Empty when it adds nothing. */
  def section: AccessSection =
    AccessSection(
      Noun("This session"),
      dirs.map(d => Help(show"${d.path} (${d.access})")) ++
        remote.ssh.map(h => Help(show"ssh ${h.host} (${h.platform.flag.word})")) ++
        remote.scp.map(h => Help(show"scp to and from $h (${RemoteSsh.scpFlag.word})")) ++
        worker.map(w => Help(show"the worker $w, through agent-worker (${Worker.flag.word})"))
    )

/** Places in groups (`accessOf` in sandbox.nix: each group depends on at most one
  * option of the mode, thus the parts of the settings can hold it), in the order of the
  * names of the groups.
  */
final case class PlaceGroups(places: Vector[Place])

object PlaceGroups:
  given upickle.default.Reader[PlaceGroups] =
    upickle.default.reader[Map[String, Vector[Place]]].map(groups => PlaceGroups(groups.toVector.sortBy(_._1).flatMap(_._2)))
