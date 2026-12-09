// A stream through a socket of the sandbox (`$AGENT_SANDBOX_SOCKETS`) to a program
// outside it, after its approval: git's fetch over ssh (agent-git-ssh) and a copy with
// scp (agent-scp-ssh). The client in the sandbox sends its request as one line. The
// program outside (socat runs it for each connection, with the connection as its input
// and output) answers `OK` or `ERR <reason>` on one line. After `OK`, socat in the
// sandbox connects the client's input and output to the socket, and the two programs
// exchange their data. See docs/agent-sandbox.md.
package agentsandbox.lib

import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import _root_.cps.*
import _root_.cps.monads.catsEffect.given

/** The settings of a client of a [[StreamHandoff]].
  *
  * @param socket
  *   The socket's name in `$AGENT_SANDBOX_SOCKETS`.
  * @param answerWait
  *   How long socat waits for the rest of the data from the other side after this side
  *   closed its input.
  */
final case class HandoffClient(socket: os.RelPath, socat: os.Path, answerWait: Seconds) derives upickle.default.Reader

object StreamHandoff:
  val ok: String = "OK"
  val errPrefix: String = "ERR "

  /** At most this long: a refusal has a short reason. */
  val answerLimit: Bytes = Bytes(4096)

  /** The program outside the sandbox: the request on its input, at most `limit` bytes.
    * None when it is not one line, or when it is too long.
    */
  def request(limit: Bytes): IO[Option[OutputLine]] = UnixSocket.readLine(FileDescriptor.stdin, limit)

  /** The program outside the sandbox: lets the data through. */
  val accept: IO[Unit] = UnixSocket.writeAll(FileDescriptor.stdout, show"$ok\n").void

  /** The program outside the sandbox: refuses the request, for `reason`. */
  def refuse(reason: Message): IO[Unit] = UnixSocket.writeAll(FileDescriptor.stdout, show"$errPrefix$reason\n").void

  /** The client in the sandbox: sends `request` to the socket of `client`, then becomes
    * socat between its input and output and the socket. Fails with the reason of a
    * refusal, or with `notConnected` when there is no socket.
    */
  def connect(name: CommandName, client: HandoffClient, request: String, notConnected: Message): ScriptT[ExitCode] =
    async[ScriptT] {
      val dir = UnixSocket.sandboxSockets
        .liftToScript
        .await
        .toRight(msg"${SandboxEnvVar.Sockets} is not set: $name runs only in agent-sandbox.")
        .orFail
        .await
      val socket = UnixSocketPath.parse(dir / client.socket).orFail.await
      val fd = UnixSocket.connect(socket).liftToScript.await.toRight(notConnected).orFail.await
      val sent = UnixSocket.writeAll(fd, show"$request\n").liftToScript.await
      failUnless(sent)(msg"could not send the request to $socket.").await
      UnixSocket.readLine(fd, answerLimit).liftToScript.await.map(_.unwrap) match
        // `-t`: after this side closes its input, the other side can still send data.
        // `shut-close` on STDIO: the client can connect through pipes, so `shutdown`
        // fails on stdout. Closing stdout when the socket ends lets the client see EOF
        // and exit instead of waiting `-t`. `shut-down` on FD: socat treats `FD:` as a
        // generic descriptor and does not call `shutdown(..., SHUT_WR)` on it without
        // this, so the peer would not see EOF until `-t` expires.
        case Some(`ok`) =>
          Proc.exec(
            CommandWords(
              Vector(
                client.socat.toString,
                "-lf",
                "/dev/null",
                "-t",
                client.answerWait.show,
                "STDIO,shut-close",
                show"FD:${fd.unwrap},shut-down"
              )
            )
          ).await

        case Some(line) if line.startsWith(errPrefix) => fail[ExitCode](Message(line.stripPrefix(errPrefix))).await

        case _ => fail[ExitCode](msg"the program outside the sandbox did not answer.").await
    }
