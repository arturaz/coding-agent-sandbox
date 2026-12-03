// Asking a coding agent a one-off question about a text, through `agent-summarize`
// (nix/module/summarize.nix): it asks the agents of its settings in their order.
package agentsandbox.lib

import cats.effect.IO

/** An instruction for a coding agent. */
object Prompt extends TextNewtype
type Prompt = Prompt.Type

/** A coding agent's answer to a [[Prompt]]. */
object AgentReply extends TextNewtype
type AgentReply = AgentReply.Type

object Summarizer:

  /** The command that asks the agents (from the PATH). */
  val command: CliWord = CliWord("agent-summarize")

  /** An agent's answer to `prompt` about `input` (a program's output, for example a
    * diff), through `agent-summarize`. None (after a warning that says why) when
    * `agent-summarize` is not installed, or when no agent answered. Callers have a
    * fallback.
    */
  def ask(prompt: Prompt, input: Stdout): IO[Option[AgentReply]] =
    IO(os.pwd)
      .flatMap(cwd => Proc.output(os.proc(command.unwrap, prompt.unwrap), cwd, stdin = input.unwrap).attempt)
      .flatMap {
        case Right((status, out)) if status.isSuccess && out.unwrap.trim.nonEmpty =>
          IO.pure(Some(AgentReply(out.unwrap.trim)))

        case Right((status, _)) => warn(msg"no agent answered ($command exited with $status).").as(None)
        case Left(e)            => warn(msg"could not run $command: $e.").as(None)
      }
