# Security policy

How to report a security problem in EulerSketch, and which versions get fixes.

## Reporting a problem

Report it privately through GitHub: open the repository's [Security tab](https://github.com/Dimensional-Strategy-Associates/euler-sketch/security) and choose **Report a vulnerability**, or go straight to the [private report form](https://github.com/Dimensional-Strategy-Associates/euler-sketch/security/advisories/new). The report is visible only to you and the maintainers.

Please do not open a public issue or pull request for a security problem, and do not send it by email.

A useful report says which part is affected (a library, the Spark or Trino plugin, or the PostgreSQL extension) and its version, and gives the smallest input that shows the problem. For a problem in reading a sketch, the sketch's bytes in Base64 are enough.

## What counts

EulerSketch reads bytes that may come from anywhere: a column, a file, another system. The [specification](docs/SPEC.md) requires every reader to reject malformed bytes with an error. A security problem is any input that makes a reader do something else, such as:

- crash the process, which in the PostgreSQL extension is a database server process;
- read or write memory it should not;
- use time or memory far out of proportion to the size of the input.

A wrong answer from well-formed input is a bug, not a security problem. Report it as an ordinary [issue](https://github.com/Dimensional-Strategy-Associates/euler-sketch/issues).

## Supported versions

Fixes go into the newest release. Before 1.0.0 there are no fixes for older releases.
