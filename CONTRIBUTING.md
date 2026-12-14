# Contributing to EulerSketch

How to change EulerSketch: the one rule about documentation, which document owns which fact, how to build and test each part, what a new port must pass, and how to propose a change to the format. The core rule is that any change that adds a feature or changes behaviour updates every affected document in the same pull request.

**Read this when** you are about to open a pull request, add a port or plugin, or report a problem.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released).

- **Up:** [Documentation index (README)](README.md#documentation)
- **Related:** [Design goals and rationale](docs/DESIGN.md) · [How it works underneath](docs/usage/how-it-works.md)
- **Deeper:** [Specification](docs/SPEC.md) · [Conformance suite format](docs/CONFORMANCE.md) · [Public benchmark](benchmarks/README.md)

## The rule: documentation changes with the code

Documentation is part of the software. A pull request that adds a feature or changes behaviour also updates, in the same pull request, every document the change touches:

- the usage hub [`docs/USAGE.md`](docs/USAGE.md) and its pages under `docs/usage/` and `docs/patterns/`;
- [`docs/SPEC.md`](docs/SPEC.md), which must describe the new behaviour before the code implements it;
- [`docs/DESIGN.md`](docs/DESIGN.md): a new or changed decision gets an entry, with its evidence and the alternatives turned down;
- [`docs/CONFORMANCE.md`](docs/CONFORMANCE.md) and the case files, when behaviour that the suite pins changes;
- the README of every port or plugin the change reaches;
- the [benchmark](benchmarks/README.md) and its committed results, when a size, an error rate or a speed could move.

A new feature gets its own page or a section of the right page, with the standard header, and an entry in the README's documentation index and in [`llms.txt`](llms.txt).

When the docs describe a behaviour, they say what actually happens and why, including edge cases and limits, and link to where the specification defines it. Nobody should need to read the code to find out what a function does.

The pull request template asks for this with one checkbox: "Docs updated for any new or changed behaviour (or: no user-facing change)."

## Which document owns which fact

Each fact has one home. Other pages link to it, and repeat only the one or two constraints a reader cannot afford to miss.

| Kind of fact | Its home |
| --- | --- |
| The byte format, the math, function names, signatures, defaults, limits, NULL and error rules | [`docs/SPEC.md`](docs/SPEC.md) |
| Why a decision was made, its evidence and the alternatives | [`docs/DESIGN.md`](docs/DESIGN.md) |
| The conformance file format and what a runner must do | [`docs/CONFORMANCE.md`](docs/CONFORMANCE.md) |
| Every size, error rate and speed | [`benchmarks/RESULTS.md`](benchmarks/RESULTS.md), produced by the benchmark. Docs quote these and link to them |
| The benchmark's datasets and their exact statistics | [`benchmarks/DATASETS.md`](benchmarks/DATASETS.md) |
| When to use EulerSketch, and how | [`docs/USAGE.md`](docs/USAGE.md) and the pages it links |
| Engine syntax, installation, supported versions, build commands of one port | That port's README |
| The cross-engine function table | Generated into [`docs/usage/functions.md`](docs/usage/functions.md) from the spec and the engine READMEs. Change the sources, then run `python3 docs/generate_function_reference.py` |

If the specification looks wrong or ambiguous, stop and ask in an issue. Do not guess, and do not change code to disagree with it.

## How the docs are written

- **A standard header on every page:** what the page answers, a "Read this when" line, the release it applies to, and Up, Related and Deeper links.
- **Answer first.** The first lines of a page hold its main answer or rule.
- **Each section stands on its own.** No "as shown above". Repeat the one fact a section needs, or link to it.
- **Link text says what is behind the link.**
- **Use the accuracy vocabulary exactly.** Users choose an accuracy level from 1 to 16. The scaling factor m appears only where the byte format is described. Wherever a level appears, say what relative error it means.
- **Precise statistics.** Say which results are certain bounds, which are estimates within the accuracy, and which are p-values from a large-sample normal approximation. Mann-Whitney is not a test of medians.
- **Every example is complete and runs.** See the next section.
- **Every claim about another tool links to that tool's documentation** and names the version it was checked against.
- **Plain style.** Short sentences, no hype.

## Examples are tested

Every example in the docs is run in continuous integration, so the docs cannot drift from the code. The first line of a fenced block says what runs it:

| Block starts with | Run by |
| --- | --- |
| ` ```sql spark ` | `DocExamplesTest` in `spark/`, part of the Spark plugin's tests |
| ` ```sql trino ` | `DocExamplesTest` in `trino/`, part of the Trino plugin's tests |
| ` ```sql postgres ` | `python3 docs/check_examples.py postgres "<connection string>"`, against a server with the extension installed |
| ` ```python ` | `python3 docs/check_examples.py python` |
| ` ```python pyspark ` | `python3 docs/check_examples.py pyspark "<plugin jar>,<core jar>"`, in a local Spark session that has the plugin. It needs the `pyspark` package of the jar's Spark line, which only that CI job installs |
| ` ```java `, ` ```rust `, ` ```scala ` | A copy of marked lines in a test source file, which the Java, Rust and Spark builds run. `python3 docs/check_examples.py structure` fails if the copies differ |

This holds for the pages under `docs/` and for every README: the root README and the README of each library, plugin and extension.

A ` ```text ` block straight after an example is its result and must match exactly. To fill results in after writing or changing an example, run the checker in record mode: add `-Ddocs.record=true` to the Maven command, or `--record` to the Python one. Then read the recorded results and make sure they say what the page claims.

`python3 docs/check_examples.py structure` also checks that every relative link and heading anchor resolves, that every page has the standard header, that the README index and `llms.txt` list every page, and that the generated function reference is current. The rules are described at the top of [`docs/check_examples.py`](docs/check_examples.py).

## Building and testing each part

Each implementation lives in its own top-level folder and depends on as little as it can. Before adding any dependency, ask in an issue: the core libraries use only their language's standard library.

| Part | Folder | Build and test |
| --- | --- | --- |
| Java core (the reference) | [`java/`](java) | `mvn verify -pl java`, on any JDK from 8 up |
| Rust port | [`rust/`](rust) | `cargo test`, from `rust/` |
| Python port (pure) | [`python/`](python) | `python -m unittest discover -s tests`, from `python/` |
| Python package (compiled) | [`python-native/`](python-native) | `pip install ./python ./python-native`, then both test suites |
| Spark plugin | [`spark/`](spark) | `mvn verify -pl spark -am -Pspark-3.5` (one profile per Spark line) |
| Trino plugin | [`trino/`](trino) | `mvn verify -pl trino -am`, on Java 23 or later |
| PostgreSQL extension | [`postgres/`](postgres) | `cargo pgrx install`, then `python3 postgres/check_server.py "<connection string>"` |
| Benchmark | [`benchmarks/`](benchmarks) | `benchmarks/run.sh --smoke` |
| Documentation | [`docs/`](docs) | `python3 docs/check_examples.py structure` and `python3 docs/check_examples.py python` |

Each folder's README has the details, the supported versions and the commands for checking a port against the Java reference on random inputs. Continuous integration runs all of it on every pull request.

`./mvnw` works in place of `mvn` where Maven is not installed: the Maven wrapper in the repository root needs only a JDK. The `Snapshot build` workflow (`.github/workflows/snapshot.yml`) builds the installable files of any commit when someone starts it by hand, as [Snapshot builds (README)](README.md#snapshot-builds) describes. It publishes nothing and tags nothing.

A release starts when a version tag such as `v0.1.0` is pushed, which only happens with John Souza's approval. The `Release` workflow (`.github/workflows/release.yml`) then checks that every version string and the changelog match the tag and that the commit's required checks passed, builds the same files as the snapshot build, and attaches them with their SHA-256 checksums to a draft GitHub release. The draft becomes public only when he publishes it. `python3 .github/scripts/release_versions.py 0.1.0` lists every file whose version string is not the one given.

CI jobs that run Maven keep its local repository between runs through the action in `.github/actions/maven-cache`, so that a job downloads from Maven Central only what has changed; use that action, not `cache: maven` of `actions/setup-java`, in a new job. `.mvn/maven.config` makes Maven, in CI and on your machine, try a refused download six more times before it gives up (the setting has one name in Maven 3.9 and another in Maven 3.10, so the file holds both). The root `pom.xml` pins the version of every Maven plugin the build uses, so that every Maven version downloads the same ones.

## Adding a port or a plugin

- **A library port is compliant only when it passes the whole conformance suite in both directions:** it decodes the reference bytes, and its own encoder writes the same bytes back. The files are in [`conformance/v1/`](conformance/v1), and [`docs/CONFORMANCE.md`](docs/CONFORMANCE.md) describes them and the runner contract.
- **An engine plugin runs the engine suite** in `conformance/v1/engine/` through its own SQL, and holds no sketch arithmetic and no number conversions of its own. Those are calls into a core library.
- **Use the specified math.** fdlibm 5.3's `log`, `exp` and `erfc`, ported line for line, with no platform math library, fast-math or fused multiply-add.
- **Add a continuous-integration job** for the new part, and add it to the README's status table, the documentation index and the quick start.

## Fixing a bug

Add a conformance case for every bug fixed in format, merge or query code, and an engine case for every bug fixed in a plugin's SQL behaviour. The Java reference generates the case files: add the case to `ConformanceCases.java` or `EngineCases.java` and regenerate with `mvn test -Dconformance.regenerate=true`.

## Changing the format or a rule

The byte format and the rules in the specification are shared by every implementation, and stored sketches must stay readable. So a change to either starts as an issue, not as code:

1. Open an issue that describes the problem and the proposed change to `docs/SPEC.md`.
2. Once the change is agreed, the specification changes first, in its own pull request.
3. The implementations, the conformance cases and the docs follow.

Benchmark figures and design rationale explain decisions. They are not an invitation to reopen them: a proposal to change a decision needs new evidence, not a restatement of an alternative that [`docs/DESIGN.md`](docs/DESIGN.md) already records.

## Releases

Only John Souza publishes packages and tags releases. For every release the full benchmark is run at the release commit, every figure in the docs is refreshed from its results, every claim about another tool is rechecked against that tool's current documentation, and the release named in each page's header is updated.

## Getting help

Open an issue on [the GitHub repository](https://github.com/Dimensional-Strategy-Associates/euler-sketch/issues). For a question about behaviour, say which engine or library and version you use and include the smallest query or program that shows it. `euler_sketch_to_text` gives a sketch as one line of text that pastes into an issue.
