# Linux

On Linux, the sandbox is bubblewrap, with nono inside it (see
[agent-sandbox.md](agent-sandbox.md)). It works on any Linux system with Nix: the
sandbox shows the system's directories that exist (`systemPaths` in
`nix/module/sandbox-settings.nix`), and the system mode finds `systemctl` and
`journalctl` where the system keeps them.

## What the kernel must allow

- **User namespaces for users.** bubblewrap makes the sandbox in a user namespace,
  without root. Most systems allow this.
- **Landlock** (Linux 5.13 or later, in the list of security modules). nono uses it.

## Ubuntu 23.10 and later: AppArmor

Ubuntu lets only a program with an AppArmor profile make a user namespace
(`/proc/sys/kernel/apparmor_restrict_unprivileged_userns` is 1). The bubblewrap from
the Nix store has no profile. Then `claude` stops with a message that says this,
because bubblewrap itself says only "setting up uid map: Permission denied".

Ubuntu's own bubblewrap has a profile. Thus:

1. Install it: `sudo apt install bubblewrap`.
2. Set `programs.agent-sandbox.linux.bwrap = "/usr/bin/bwrap";`.
3. Switch to the new settings (for example, `home-manager switch`), and run `claude`
   again.

Do not turn the restriction off for all programs
(`sysctl kernel.apparmor_restrict_unprivileged_userns=0`): it protects the whole
system, not only the agents.

## NixOS

The agents' programs come from their vendors, and they are generic Linux programs.
They need nix-ld: import the flake's `nixosModules.default` (`nix/nixos.nix`).
