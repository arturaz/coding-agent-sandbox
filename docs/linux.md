# Linux

On Linux, the sandbox is bubblewrap, with nono inside it (see
[agent-sandbox.md](agent-sandbox.md)). It works on any Linux system with Nix: the
sandbox shows the system's directories that exist (`systemPaths` in
`nix/module/sandbox-settings.nix`), and a mode with `--system` finds `systemctl` and
`journalctl` where the system keeps them.

## What the kernel must allow

- **User namespaces for users.** bubblewrap makes the sandbox in a user namespace,
  without root. Most systems allow this.
- **Landlock** (Linux 5.13 or later, in the list of security modules). nono uses it.

## Ubuntu 23.10 and later: AppArmor

Ubuntu lets only a program with an AppArmor profile make a user namespace
(`/proc/sys/kernel/apparmor_restrict_unprivileged_userns` is 1). The bubblewrap from
the Nix store has no profile. Before the agent starts, the commands run bubblewrap
one time. When it fails, `claude` stops with a message that says what to do, because
bubblewrap itself says only "setting up uid map: Permission denied".

Ubuntu's own profile for `/usr/bin/bwrap` (`bwrap-userns-restrict`) does not work.
Ubuntu 25.04 and later load it, and Ubuntu 24.04 has it only in the package
`apparmor-profiles`, without loading it. It removes all capabilities from the programs
that bubblewrap starts. nono, in the sandbox, needs `CAP_SYS_ADMIN` for its network
namespace, and stops with "namespace isolation (net,loopback) is not available on this
host". Thus give `/usr/bin/bwrap` a profile that does not confine it:

1. Install the system's bubblewrap: `sudo apt install bubblewrap`.
2. On Ubuntu 25.04 and later, turn off Ubuntu's profile, which has the same name:
   `sudo ln -s /etc/apparmor.d/bwrap-userns-restrict /etc/apparmor.d/disable/` and
   `sudo apparmor_parser --remove /etc/apparmor.d/bwrap-userns-restrict`.
3. Write this profile to `/etc/apparmor.d/bwrap`, and load it with
   `sudo apparmor_parser --replace /etc/apparmor.d/bwrap`:

   ```
   abi <abi/4.0>,
   include <tunables/global>

   profile bwrap /usr/bin/bwrap flags=(unconfined) {
     userns,
   }
   ```

4. Set `programs.agent-sandbox.linux.bwrap = "/usr/bin/bwrap";`.
5. Switch to the new settings (for example, `home-manager switch`), and run `claude`
   again.

With this profile, all programs can make a user namespace through `/usr/bin/bwrap`.
Give the profile only to that path, which only root can change. Never give it to a
path in the Nix store: each user can add a program to the store.

Do not turn the restriction off for all programs
(`sysctl kernel.apparmor_restrict_unprivileged_userns=0`): it protects the whole
system, not only the agents.

## NixOS

The agents' programs come from their vendors, and they are generic Linux programs.
They need nix-ld: import the flake's `nixosModules.default` (`nix/nixos.nix`).
