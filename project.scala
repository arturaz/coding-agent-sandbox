// The build settings of the program `agent-sandbox`: Scala version, dependencies,
// compiler options. They are all in this one file (scala-cli warns when directives are
// spread over several files), at the repository's root: Metals needs project.scala in
// its workspace's directory (https://github.com/scalameta/metals/issues/9009).
// packages/agent-sandbox.nix builds it with scala/.
//> using scala 3.9.0
// No `using jvm`: the compiler and Scala Native's linker run on the JDK of JAVA_HOME,
// not on a JDK that scala-cli downloads. The sandbox does not let scala-cli download a
// JDK. The Nix build gives its JDK with --java-home (packages/scala-native.nix). The
// program is a native binary, thus the JDK does not run it.
// Scala Native: a native binary that starts in milliseconds, with no JVM.
//> using platform scala-native
//> using nativeVersion 0.5.13
// Debug mode, also for the Nix build: the build is faster, mostly because clang does
// not optimize. The program starts other programs and waits for them, and socat and
// the MCP bridge (scala/lib/McpBridge.scala) relay the data. Thus a slower binary does not make a difference to the
// user. The cost: a larger binary, in the store and in the binary cache.
//> using nativeMode debug
// `::` before the version: the library's Scala Native build.
//> using dep io.github.arturaz::yantl::0.4.3
//> using dep org.typelevel::cats-effect::3.7.1
// Direct style for EitherT[IO, ...]: dotty-cps-async's async/await, with its own
// cats-effect instances (not typelevel's cats-effect-cps, which is stuck on
// dotty-cps-async 0.9.21).
//> using dep io.github.dotty-cps-async::cps-async-connect-cats-effect::1.4.0
//> using dep com.lihaoyi::os-lib::0.11.10
//> using dep com.monovore::decline::2.6.2
//> using dep com.lihaoyi::upickle::4.4.3
// URLs (agent-open-url) and the addresses of servers (ip4s, which it brings).
//> using dep org.http4s::http4s-core::0.23.39
// The MCP bridge's HTTP client (scala/lib/McpBridge.scala), to a server on the
// loopback: ember, without TLS.
//> using dep org.http4s::http4s-ember-client::0.23.39
// The packets of SFTP (the filter of `scp` in agent-host-command, scala/lib/Sftp.scala):
// scodec's codecs, fs2-scodec's decoder of a stream of bytes, and fs2-io's streams of
// a program's input and output. The fs2 version is the one that http4s-core brings.
//> using dep org.scodec::scodec-core::2.3.3
//> using dep co.fs2::fs2-scodec::3.15.0
//> using dep co.fs2::fs2-io::3.15.0
// The unit tests (scala/unit/, files `*.test.scala`): weaver, with cats-effect.
//> using test.dep org.typelevel::weaver-cats::0.13.1
//> using testFramework weaver.framework.CatsEffect
// -Wunused without explicits and patvars: dotty-cps-async's expansion of `async[F] { ... }`
// warns "unused explicit parameter" about every async block
// (https://github.com/dotty-cps-async/dotty-cps-async/issues/143). It also warns
// "unused pattern variable" about `val (a, b) = x.await` with both used.
// -Wnonunit-statement and -Wvalue-discard: a value computed and dropped fails the build,
// e.g. an effect built but never sequenced (so never run). A deliberate discard says
// `: Unit`, or `val _ =` inside an `async` block (its rewrite loses the ascription).
//> using options -deprecation -feature -Wunused:imports,privates,locals,implicits,nowarn -Wnonunit-statement -Wvalue-discard -Werror
