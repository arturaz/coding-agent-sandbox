// JSON (upickle's ujson): reading text as JSON and a value nested in it, without
// throwing, reading it as a type, and the user's home in place of `~` in a JSON value.
package agentsandbox.lib

import cats.syntax.all.*

/** The name of a field of a JSON object. */
object JsonKey extends TextNewtype
type JsonKey = JsonKey.Type

/** A relative path without `..`, as JSON has it: a string. */
given upickle.default.ReadWriter[os.SubPath] = upickle.default.readwriter[String].bimap(_.toString, os.SubPath(_))

/** The path to a value in a JSON value, as text: `mcpServers.metals.args[1]`. A key
  * with other characters than letters, digits, `-` and `_` is in brackets, as JSON
  * text: `projects["/home/a"]`.
  */
object JsonPath extends TextNewtype:
  extension (path: JsonPath)
    def /(key: String): JsonPath =
      if key.matches("[A-Za-z0-9_-]+") then JsonPath(if path.unwrap.isEmpty then key else show"$path.$key")
      else JsonPath(show"$path[${ujson.Str(key).render()}]")

    def /(index: Int): JsonPath = JsonPath(show"$path[$index]")
type JsonPath = JsonPath.Type

/** A value in JSON that is not an object or an array (or one that is empty), with its
  * path.
  */
final case class JsonLeaf(path: JsonPath, value: ujson.Value):
  /** `<path> = <value as JSON>`. */
  def line: String = show"$path = ${value.render()}"

/** The parts of a JSON value that a check accepts: an allowlist. In JSON, `true` is
  * `All`, and an object is `Fields`.
  */
enum JsonAllowed:
  /** All of the value. */
  case All

  /** Of an object, only these fields, each with the parts of its value that the check
    * accepts. The check does not accept the other fields, nor a value that is not an
    * object.
    *
    * @param fields
    *   The accepted fields. Empty: the check accepts no field.
    */
  case Fields(fields: Map[JsonKey, JsonAllowed])

object JsonAllowed:
  given upickle.default.Reader[JsonAllowed] = upickle.default.reader[ujson.Value].map(fromJson)

  /** `true` as `All`, an object as `Fields`. Another value throws: the settings that
    * Nix writes have no other value here.
    */
  private def fromJson(json: ujson.Value): JsonAllowed = json match
    case ujson.True => All

    case ujson.Obj(fields) =>
      Fields(fields.toMap.map((key, value) => JsonKey(key) -> fromJson(value)))

    case other => throw upickle.core.Abort(show"true or an object, not ${other.render()}")

object Json:

  /** The leaves (`leaves`) of `json` that `allowed` does not accept, each with its path
    * after `at`. A field that is not in `allowed` gives all of its leaves, also a field
    * that nobody knows of. Thus the check fails closed.
    */
  def leavesExcept(json: ujson.Value, allowed: JsonAllowed, at: JsonPath): Vector[JsonLeaf] = allowed match
    case JsonAllowed.All => Vector.empty

    case JsonAllowed.Fields(accepted) =>
      json match
        case ujson.Obj(fields) =>
          fields.toVector.flatMap((key, value) =>
            accepted.get(JsonKey(key)) match
              case None => leaves(value, at / key)
              case Some(inner) => leavesExcept(value, inner, at / key)
          )

        case other => leaves(other, at)

  /** The values in `json` that are not objects or arrays, each with its path after
    * `at`. An empty object or array is one value. Thus a large value shows as one line
    * for each of its parts.
    */
  def leaves(json: ujson.Value, at: JsonPath): Vector[JsonLeaf] = json match
    case ujson.Obj(fields) if fields.nonEmpty => fields.toVector.flatMap((key, value) => leaves(value, at / key))

    case ujson.Arr(items) if items.nonEmpty => items.toVector.zipWithIndex.flatMap((value, i) => leaves(value, at / i))

    case other => Vector(JsonLeaf(at, other))

  /** The leaves (`leaves`) of the values at `keys` in `json`, outermost key first. The
    * key `*` stands for each field of an object. Nothing where a key is missing.
    */
  def leavesAt(json: ujson.Value, keys: List[JsonKey], at: JsonPath = JsonPath("")): Vector[JsonLeaf] =
    keys match
      case Nil => leaves(json, at)

      case key :: rest =>
        json.objOpt.toVector.flatMap(fields =>
          if key.unwrap == "*" then fields.toVector.flatMap((name, value) => leavesAt(value, rest, at / name))
          else fields.get(key.unwrap).toVector.flatMap(value => leavesAt(value, rest, at / key.unwrap))
        )

  /** `json` without the values at `keys`, outermost key first. The key `*` stands for
    * each field of an object or each item of an array. Missing keys change nothing.
    */
  def without(json: ujson.Value, keys: List[JsonKey]): ujson.Value = keys match
    case Nil => json

    case key :: Nil =>
      json match
        case ujson.Obj(fields) =>
          if key.unwrap == "*" then ujson.Obj()
          else ujson.Obj.from(fields.view.filterKeys(_ != key.unwrap))

        case ujson.Arr(_) if key.unwrap == "*" => ujson.Arr()

        case other => other

    case key :: rest =>
      json match
        case ujson.Obj(fields) =>
          if key.unwrap == "*" then ujson.Obj.from(fields.view.mapValues(without(_, rest)))
          else
            ujson.Obj.from(fields.map((name, value) => if name == key.unwrap then name -> without(value, rest) else name -> value))

        case ujson.Arr(items) if key.unwrap == "*" => ujson.Arr.from(items.map(without(_, rest)))

        case other => other

  /** `text` as JSON, if it is. */
  def read(text: String): Option[ujson.Value] = scala.util.Try(ujson.read(text)).toOption

  /** `text` as JSON. If it is not JSON, fails with "<what>: not JSON: <its start>."
    * `what` names the answer (the server, the request).
    */
  def parse(text: String, what: Noun): ScriptT[ujson.Value] =
    read(text).toRight(msg"$what: not JSON: ${text.take(300)}.").orFail

  /** `text` as an `A`. If it is not one, fails with "<what>: not <expected>: <why>."
    * `what` names the text (a file), `expected` the value (`a list of files`).
    */
  def decode[A: upickle.default.Reader](text: String, what: Noun, expected: Noun): ScriptT[A] =
    Either
      .catchNonFatal(upickle.default.read[A](text))
      .leftMap(e => msg"$what: not $expected: ${e.getMessage}.")
      .orFail

  /** `json` with `home` in place of `~`, at all depths. Only in the strings that are
    * `~` or that start with `~/`, not in the keys of objects, and not in string values
    * of the fields in `keep` (such as `remote`, a path on a remote host).
    */
  def inHome(json: ujson.Value, home: os.Path, keep: Set[String] = Set("remote")): ujson.Value = json match
    case ujson.Str(text) if text == "~" || text.startsWith("~/") => ujson.Str(home.toString + text.drop(1))

    case ujson.Arr(items) => ujson.Arr.from(items.map(inHome(_, home, keep)))

    case ujson.Obj(fields) =>
      ujson.Obj.from(fields.map {
        case (key, value: ujson.Str) if keep.contains(key) => key -> value

        case (key, value) => key -> inHome(value, home, keep)
      })

    case other => other

  /** `a` and `b` merged (nix/lib/parts.nix): the fields of both objects, two objects at
    * one field merged again, and two arrays one after the other. Another value in both
    * is an error, with its path from `at`.
    */
  def merge(a: ujson.Value, b: ujson.Value, at: JsonPath): Either[Message, ujson.Value] = (a, b) match
    case (ujson.Obj(x), ujson.Obj(y)) =>
      y.toVector
        .foldLeftM(x.toVector) { case (fields, (key, value)) =>
          Option(fields.indexWhere(_._1 == key)).filter(_ >= 0) match
            case None    => Right(fields :+ (key -> value))
            case Some(i) => merge(fields(i)._2, value, at / key).map(merged => fields.updated(i, key -> merged))
        }
        .map(ujson.Obj.from)

    case (ujson.Arr(x), ujson.Arr(y)) => Right(ujson.Arr.from(x ++ y))

    case _ =>
      val where = if at.unwrap.isEmpty then "the top" else at.unwrap
      Left(msg"Both have a value at $where, and not two objects or two arrays: they do not merge.")

extension (json: ujson.Value)
  /** The value at `path` (object keys, outermost first), if every step is an object
    * holding the next key.
    */
  def at(path: String*): Option[ujson.Value] =
    path.foldLeft(Option(json))((value, key) => value.flatMap(_.objOpt).flatMap(_.get(key)))
