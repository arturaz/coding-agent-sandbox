# The program of the coding agents' sandbox, `agent-sandbox` (project.scala + scala/).
# The commands of nix/module/ run its subcommands through nix/lib/scripts-command.nix.
{ callPackage, s2n-tls }:

callPackage ./scala-native.nix { } {
  name = "agent-sandbox";
  root = ../.;
  dirs = [ "scala" ];
  description = "The commands of the coding agents' sandbox";
  # The unit tests of scala/unit/.
  tests = true;

  # After a change to project.scala's dependencies, the build says the new hash.
  depsHash = "sha256-YZ39M5Ld6BZTyKab8KVTOq2Rg3jH/vvzlDSi8u0oObU=";

  # fs2-io's TLS (linked by http4s Ember even with `withoutTLSContext`) on Scala Native.
  buildInputs = [ s2n-tls ];
}
