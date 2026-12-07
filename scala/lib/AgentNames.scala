// The names that choose a coding agent's command: the agent, its profile
// (nix/module/profiles.nix) and its mode (nix/module/modes.nix).
package agentsandbox.lib

/** An agent's name in `programs.agent-sandbox.agents`: `claude`. */
object AgentName extends TextNewtype
type AgentName = AgentName.Type

/** A profile's name in `programs.agent-sandbox.profiles.<agent>`: `work`. */
object ProfileName extends TextNewtype
type ProfileName = ProfileName.Type

/** The name of a mode, as the user types it (modes.nix): `home`. A variant of a mode
  * with flags has a [[VariantName]] (`sandbox+open`).
  */
object ModeName extends TextNewtype:
  /** The mode of `<agent>` itself. */
  val sandbox: ModeName = ModeName("sandbox")

  /** The mode without the sandbox (sandbox.nix, not modes.nix). */
  val unsandboxed: ModeName = ModeName("unsandboxed")
type ModeName = ModeName.Type
