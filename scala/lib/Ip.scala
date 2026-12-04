// IPv4 addresses, TCP/UDP ports, MAC addresses and the addresses of servers: ip4s'
// types (on the classpath through fs2 and http4s), which are valid by construction
// (`Ipv4Address.fromString`, `Port.fromInt`, `MacAddress.fromString`,
// `SocketAddress.fromString`, and the literals `ipv4"192.168.0.2"`,
// `port"7000"`, checked when compiling: import `com.comcast.ip4s.port`). Exported here,
// with their JSON: upickle reads only valid values. Also a free port of the loopback.
package agentsandbox.lib

import cats.effect.IO
import cats.syntax.all.*
import com.comcast.ip4s
import upickle.default.{ReadWriter, readwriter}

export ip4s.{Host, Ipv4Address, MacAddress, Port, SocketAddress}

/** An IPv4 address in JSON: its text (`"192.168.0.2"`). Reading fails for anything
  * else.
  */
given ReadWriter[Ipv4Address] = readwriter[String].bimap(
  _.toString,
  text => Ipv4Address.fromString(text).getOrElse(throw upickle.core.Abort(show"not an IPv4 address: $text"))
)

/** A port in JSON: its number. Reading fails for one outside 0 to 65535. */
given ReadWriter[Port] = readwriter[Int].bimap(
  _.value,
  number => Port.fromInt(number).getOrElse(throw upickle.core.Abort(show"not a port: $number"))
)

/** A MAC address in JSON: its text (`"AE:98:47:8F:B4:D7"`, any case). Reading fails for
  * anything else.
  */
given ReadWriter[MacAddress] = readwriter[String].bimap(
  _.toString,
  text => MacAddress.fromString(text).getOrElse(throw upickle.core.Abort(show"not a MAC address: $text"))
)

/** A server's address in JSON: `"<host>:<port>"` (`"db.lan:5432"`), with an IPv6
  * address in brackets (`"[fd00::5]:5432"`). Reading fails for anything else.
  */
given ReadWriter[SocketAddress[Host]] = readwriter[String].bimap(
  _.toString,
  text => SocketAddress.fromString(text).getOrElse(throw upickle.core.Abort(show"not <host>:<port>: $text"))
)

/** A TCP port of 127.0.0.1 that no program listens on now: the system gives it to a
  * socket that closes at once. Another program can take it before the caller uses it.
  * None: the system gave no port.
  */
def freeLoopbackPort: IO[Option[Port]] =
  IO.blocking {
    val socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
    try socket.getLocalPort
    finally socket.close()
  }.attempt.map(_.toOption.flatMap(Port.fromInt))

/** Whether 127.0.0.1:`port` accepts a TCP connection now. */
def canConnectLoopback(port: Port): IO[Boolean] =
  IO.blocking {
    val socket = new java.net.Socket()
    try
      socket.connect(new java.net.InetSocketAddress("127.0.0.1", port.value), 500)
      true
    finally socket.close()
  }.attempt.map(_.getOrElse(false))
