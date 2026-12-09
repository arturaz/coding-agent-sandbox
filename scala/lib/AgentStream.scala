// The stream-json protocols of the coding agents: how a prompt goes to an agent on its
// input, and how a program reads the events of its output (`--output-format
// stream-json`). agent-summarize (agy) and agent-worker-host (Claude Code and agy) use
// them. See docs/agent-sandbox.md.
package agentsandbox.lib

/** The ID of a conversation that agy keeps. */
object AgyConversation extends TextNewtype
type AgyConversation = AgyConversation.Type

/** The number of turns that an agent says it used. */
object TurnCount extends IntNewtype
type TurnCount = TurnCount.Type

/** What an agent's stream-json output says about its run.
  *
  * @param session
  *   The ID of the agent's session (Claude Code) or conversation (agy), with which a
  *   next run continues it. None: the output has no ID, or the ID is not a UUID.
  * @param turns
  *   The turns that the agent used. None: the output does not say.
  * @param reply
  *   The agent's last answer, or why there is none.
  */
final case class StreamOutcome(session: Option[AgentSessionId], turns: Option[TurnCount], reply: Either[Message, AgentReply])

object AgentStream:

  /** The events in `out`, one JSON value on each line. It skips a line that is not
    * JSON.
    */
  def events(out: Stdout): Vector[ujson.Value] = out.unwrap.linesIterator.toVector.flatMap(Json.read)

  /** The text of `field` of `event`, if it is a string. */
  private def text(event: ujson.Value, field: String*): Option[String] = event.at(field*).flatMap(_.strOpt)

  /** `text` trimmed as an answer, or why it is not one (it is empty). */
  def reply(text: String): Either[Message, AgentReply] =
    val trimmed = text.trim
    if trimmed.isEmpty then Left(msg"an empty answer.") else Right(AgentReply(trimmed))

  /** The message of agy's `--input-format stream-json` with `blocks`, as one line. Each
    * block is a block of text.
    */
  def agyMessage(blocks: Vector[String]): String =
    val content = blocks.map(text => ujson.Obj("type" -> "text", "text" -> text))
    ujson.Obj("event" -> "user", "message" -> ujson.Obj("content" -> ujson.Arr.from(content))).render() + "\n"

  /** The conversation of agy's answer in `out`: the `init` event and the `result` event
    * have its ID.
    */
  def agyConversation(out: Stdout): Option[AgyConversation] =
    events(out)
      .flatMap(e => text(e, "conversation_id").orElse(text(e, "result", "conversation_id")))
      .headOption
      .map(AgyConversation(_))

  /** The answer in `out`, the output of agy's `--output-format stream-json`: the
    * `response` of the last `result` event. Else why there is none.
    */
  def agyReply(out: Stdout): Either[Message, AgentReply] =
    val result = events(out).filter(text(_, "event").contains("result")).lastOption.flatMap(_.at("result"))
    result
      .toRight(msg"no result event.")
      .flatMap(r =>
        text(r, "status") match
          case Some("SUCCESS") => text(r, "response").toRight(msg"a result without a response.")
          case Some(status)    => Left(msg"the status $status (${text(r, "error").getOrElse("")}).")
          case None            => Left(msg"a result without a status.")
      )
      .flatMap(reply)

  /** What agy's `--output-format stream-json` in `out` says. agy does not count turns. */
  def agyOutcome(out: Stdout): StreamOutcome =
    StreamOutcome(agyConversation(out).flatMap(c => AgentSessionId.parse(c.unwrap)), None, agyReply(out))

  /** What Claude Code's `--output-format stream-json` in `out` says: its last `result`
    * event has the answer (`result`), the turns (`num_turns`), and whether it failed
    * (`is_error`, `subtype`). Each event has the session's ID (`session_id`).
    */
  def claudeOutcome(out: Stdout): StreamOutcome =
    val all = events(out)
    val result = all.filter(text(_, "type").contains("result")).lastOption
    val session = (result.toVector ++ all).flatMap(text(_, "session_id")).flatMap(AgentSessionId.parse).headOption
    val turns = result.flatMap(_.at("num_turns")).flatMap(_.numOpt).map(n => TurnCount(n.toInt))
    val answer = result
      .toRight(msg"no result event.")
      .flatMap(r =>
        val failed = r.at("is_error").flatMap(_.boolOpt).getOrElse(false)
        val subtype = text(r, "subtype").getOrElse("")
        if failed || subtype != "success" then
          Left(msg"the result $subtype: ${text(r, "result").orElse(text(r, "error")).getOrElse("no text")}.")
        else text(r, "result").toRight(msg"a result without a text.")
      )
      .flatMap(reply)
    StreamOutcome(session, turns, answer)
