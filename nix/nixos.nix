# What the coding agents of nix/module/ need from NixOS. They run in a
# sandbox, in the home of the user. See docs/agent-sandbox.md.
{
  # The agents' programs come from their vendors. They are generic Linux programs that
  # expect a normal dynamic loader.
  programs.nix-ld.enable = true;
}
