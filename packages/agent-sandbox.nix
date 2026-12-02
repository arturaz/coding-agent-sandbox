# The program of the coding agents' sandbox, `agent-sandbox` (project.scala + scala/).
# The commands of nix/module/ run its subcommands through nix/lib/scripts-command.nix.
{ callPackage }:

callPackage ./scala-native.nix { } {
  name = "agent-sandbox";
  root = ../.;
  dirs = [ "scala" ];
  description = "The commands of the coding agents' sandbox";

  # After a change to project.scala's dependencies, the build says the new hash.
  depsHash = "sha256-P/H9rfOevXZQKzxMX93AgjVuKVyViXtNE+lsIVT7vXs=";
}
