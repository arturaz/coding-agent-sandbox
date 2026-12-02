// Time: printing how long things took (measure with cats-effect's `.timed`), seconds
// in settings, waiting for something to happen, the local date and time (libc's).
package agentsandbox.lib

import cats.Show
import cats.syntax.all.*
import cats.effect.IO
import scala.concurrent.duration.*
import yantl.Newtype

/** How long something took, shown as 75 s -> "1m 15s", 42 s -> "42s" (whole seconds,
  * rounded down).
  */
object Elapsed extends Newtype.WithoutValidationOf[FiniteDuration]:
  given Show[Elapsed] = Show.show { elapsed =>
    val s = elapsed.unwrap.toSeconds
    if s >= 60 then show"${s / 60}m ${s % 60}s" else show"${s}s"
  }
type Elapsed = Elapsed.Type

/** A number of seconds, e.g. in a NixOS module's settings. */
object Seconds extends IntNewtype:
  extension (seconds: Seconds) def duration: FiniteDuration = seconds.unwrap.seconds
type Seconds = Seconds.Type

/** A number of days, e.g. in a NixOS module's settings. */
object Days extends IntNewtype
type Days = Days.Type

object Poll:

  /** Runs `attempt`, `every` apart, until `done` holds of its result, but not past
    * `deadline` (of `IO.monotonic`, so several waits can share one). Returns its last
    * result. Runs it at least once.
    */
  def until[A](attempt: IO[A], every: FiniteDuration, deadline: FiniteDuration)(done: A => Boolean): IO[A] =
    attempt.flatMap(result =>
      if done(result) then IO.pure(result)
      else
        IO.monotonic.flatMap(now =>
          if now >= deadline then IO.pure(result) else IO.sleep(every) >> until(attempt, every, deadline)(done)
        )
    )

  /** As [[until]], with the deadline `within` from now. */
  def within[A](attempt: IO[A], every: FiniteDuration, within: FiniteDuration)(done: A => Boolean): IO[A] =
    IO.monotonic.flatMap(now => until(attempt, every, now + within)(done))

/** The time where this process is (`$TZ`, else /etc/localtime), through libc, because
  * Scala Native's java.time has no time zones of its own (no tzdb).
  */
object LocalClock:
  import scala.scalanative.posix.time.{localtime_r, mktime, time_t, tm}
  import scala.scalanative.posix.timeOps.*
  import scala.scalanative.unsafe.*

  /** The instant `local` is, here (on a daylight saving change, mktime's choice). */
  def instantOf(local: java.time.LocalDateTime): IO[java.time.Instant] = IO {
    val t = stackalloc[tm]()
    t.tm_year = local.getYear - 1900
    t.tm_mon = local.getMonthValue - 1
    t.tm_mday = local.getDayOfMonth
    t.tm_hour = local.getHour
    t.tm_min = local.getMinute
    t.tm_sec = local.getSecond
    // Unknown: mktime works out whether daylight saving time is on.
    t.tm_isdst = -1
    java.time.Instant.ofEpochSecond(mktime(t).toLong)
  }

  /** The date and time that `instant` is, here (to the millisecond). */
  def at(instant: java.time.Instant): IO[java.time.LocalDateTime] = IO {
    val seconds = stackalloc[time_t]()
    !seconds = instant.getEpochSecond.toSize
    val t = stackalloc[tm]()
    val _ = localtime_r(seconds, t)
    val nanos = (instant.toEpochMilli % 1000).toInt * 1000000
    java.time.LocalDateTime.of(t.tm_year + 1900, t.tm_mon + 1, t.tm_mday, t.tm_hour, t.tm_min, t.tm_sec, nanos)
  }

  /** The date and time now, here (to the millisecond). */
  val now: IO[java.time.LocalDateTime] = IO.realTimeInstant.flatMap(at)

  /** Today's date, here. */
  val today: IO[java.time.LocalDate] = now.map(_.toLocalDate)
