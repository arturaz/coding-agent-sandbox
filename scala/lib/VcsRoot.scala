// The root of the jj or git repository that a directory is in.
package agentsandbox.lib

import cats.effect.IO

object VcsRoot:

  /** The root of the jj or git repository that `dir` is in: the nearest directory at
    * or above `dir` that has a `.jj` or a `.git`. None outside a repository.
    */
  def of(dir: os.Path): IO[Option[os.Path]] = IO.blocking {
    Iterator
      .iterate(dir)(_ / os.up)
      .takeWhile(_ != os.root)
      .find(d => os.exists(d / ".jj") || os.exists(d / ".git"))
  }
