# The program of the coding agents' sandbox, `agent-sandbox` (project.scala + scala/).
# The commands of nix/module/ run its subcommands through nix/lib/scripts-command.nix.
{ callPackage }:

callPackage ./scala-native.nix { } {
  name = "agent-sandbox";
  root = ../.;
  dirs = [ "scala" ];
  description = "The commands of the coding agents' sandbox";
  # The unit tests of scala/unit/.
  tests = true;

  # After a change to project.scala's dependencies, the build says the new hash.
  depsHash = "sha256-Jtqxhoj1RfGO7jY5Jr+GZwQCpuVHQB8WIsjxvstlgGw=";
}
