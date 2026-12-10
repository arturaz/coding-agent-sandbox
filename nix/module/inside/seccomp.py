# Linux: runs a command (argv[1:]) with a seccomp filter, in nono, just before
# the agent (`Backend.Bubblewrap` in agent-sandbox). The command and all the
# programs that it starts cannot:
# - make a user namespace. In one, a program gets all capabilities, and can use
#   parts of the kernel that a normal user cannot reach (netfilter, mounts).
#   Many bugs that make a user root start there. nono makes its own user
#   namespace before this filter, for the network.
# - put input into the terminal (TIOCSTI) or into a virtual console
#   (TIOCLINUX). The shell outside the sandbox would read it after the agent
#   stops, and run it as a command.
import errno
import os
import sys

import seccomp

# From the kernel's <linux/sched.h> and <asm-generic/ioctls.h>. Python's
# termios has TIOCSTI, but not TIOCLINUX.
CLONE_NEWUSER = 0x10000000
TIOCSTI = 0x5412
TIOCLINUX = 0x541C

# The 32-bit system calls of a 64-bit kernel. Without them, libseccomp stops a
# 32-bit program at its first system call.
COMPAT = {
    seccomp.Arch.X86_64: [seccomp.Arch.X86, seccomp.Arch.X32],
    seccomp.Arch.AARCH64: [seccomp.Arch.ARM],
}

refuse = seccomp.ERRNO(errno.EPERM)
f = seccomp.SyscallFilter(defaction=seccomp.ALLOW)
# The Arch constants are signed, but system_arch() gives the same token
# unsigned. Without the mask, no key matches, no 32-bit architecture is
# added, and libseccomp kills each 32-bit program.
native = seccomp.system_arch()
# Workaround for https://github.com/seccomp/libseccomp/issues/513
compat = [v for k, v in COMPAT.items() if k & 0xFFFFFFFF == native]
for arch in compat[0] if compat else []:
    f.add_arch(arch)

for call in ["unshare", "clone"]:
    f.add_rule(
        refuse,
        call,
        seccomp.Arg(0, seccomp.MASKED_EQ, CLONE_NEWUSER, CLONE_NEWUSER),
    )

# clone3 has its flags in memory, which a filter cannot read. "Not
# supported": then the C libraries use clone.
f.add_rule(seccomp.ERRNO(errno.ENOSYS), "clone3")

# The kernel reads only the low 32 bits of the request.
for request in [TIOCSTI, TIOCLINUX]:
    f.add_rule(
        refuse,
        "ioctl",
        seccomp.Arg(1, seccomp.MASKED_EQ, 0xFFFFFFFF, request),
    )

f.load()
os.execvp(sys.argv[1], sys.argv[1:])
