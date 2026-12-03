// Nix code that a program prints for the user to copy into the settings.
package agentsandbox.lib

object NixText:

  /** `text` as a Nix string in double quotes, with `\`, `"` and `${` escaped. */
  def string(text: String): String =
    "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("${", "\\${") + "\""
