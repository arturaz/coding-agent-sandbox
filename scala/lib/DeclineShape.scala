// A decline command's shape, for completion (Completion.scala). decline keeps the
// structure of its options private (it cannot expose it and keep Opts' Alternative
// laws, https://github.com/bkirwi/decline/issues/250). This file is in decline's
// package so that it can read it. It is the only code that uses decline's internals,
// so an upgrade that changes them breaks only this file.
package com.monovore.decline

import cats.syntax.all.*
import agentsandbox.lib.*

object DeclineShape:
  def of(command: Command[?]): CliShape = opts(command.options)

  private def opts(o: Opts[?]): CliShape = o match
    case Opts.Pure(_) | Opts.Missing | Opts.Env(_, _, _) => CliShape.empty
    case Opts.App(f, a)                                 => opts(f) |+| opts(a)
    case Opts.OrElse(a, b)                              => opts(a) |+| opts(b)
    case Opts.Single(one)                               => opt(one, Repeats.Once)
    case Opts.Repeated(one)                             => opt(one, Repeats.Many)

    case Opts.Subcommand(command) =>
      CliShape.empty.copy(subcommands = Vector(CliSubcommand(CommandName(command.name), of(command))))
    case Opts.Validate(value, _) => opts(value)
    case Opts.HelpFlag(flag)     => opts(flag)

  private def opt(o: Opt[?], repeats: Repeats): CliShape = o match
    case Opt.Regular(names, metavar, _, _) => option(names, Some(Metavar(metavar)))
    // Its value comes only after `=`, so the next word is not its value.
    case Opt.OptionalOptArg(names, _, _, _) => option(names, None)
    case Opt.Flag(names, _, _)              => option(names, None)
    case Opt.Argument(metavar) => CliShape.empty.copy(positionals = Vector(Positional(Metavar(metavar), repeats)))

  private def option(names: List[Opts.Name], value: Option[Metavar]): CliShape =
    val named = names.toVector.map {
      case Opts.LongName(flag)  => OptionName(show"--$flag")
      case Opts.ShortName(flag) => OptionName(show"-${flag.toString}")
    }
    CliShape.empty.copy(options = Vector(CliOption(named, value)))
