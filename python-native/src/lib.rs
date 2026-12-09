//! EulerSketch for Python, compiled: the two sketch classes of the `eulersketch` package,
//! written over the Rust port in `rust/`.
//!
//! The pure Python package in `python/` defines the API, and this module must behave exactly as
//! it does: the same names, the same arguments, the same errors. The pure package imports this
//! module when it is installed and hands its two class names over to it, so users always write
//! `import eulersketch`. Its test suite runs against both.
//!
//! Every number comes from the Rust port, which follows docs/SPEC.md bit for bit. This file only
//! turns Python values into Rust ones and back. In particular it never converts a whole number
//! or a decimal to a double itself: those go through the port's own conversions.
//!
//! A method that can run Python code, such as an `__index__` or the iterator behind
//! `add_many`, finishes that work before it borrows the sketch, so that code may use the same
//! sketch freely.

use eulersketch::convert::{decimal_str_to_f64, i64_to_f64};
use eulersketch::{
    fdlibm, Error, EulerSketch as Core, LadderEulerSketch as CoreLadder, ValueWithBounds,
};
use pyo3::exceptions::{PyOverflowError, PyTypeError, PyValueError};
use pyo3::prelude::*;
use pyo3::sync::PyOnceLock;
use pyo3::types::{PyBool, PyBytes, PyDict, PyFloat, PyInt, PyString, PyTuple, PyType};

/// The version of the Python distribution, which is always the pure package's own version. The
/// pure package uses this module only when the two match.
const VERSION: &str = "0.1.0.dev0";

// ------------------------------------------------------------------ errors

/// A class from the pure package's `_errors` module. Both implementations raise the same three
/// classes, so `except` clauses do not depend on which one is in use.
fn error_class<'py>(
    py: Python<'py>,
    cell: &'static PyOnceLock<Py<PyType>>,
    name: &str,
) -> PyResult<&'py Bound<'py, PyType>> {
    cell.import(py, "eulersketch._errors", name)
}

fn malformed(py: Python<'_>, code: &str) -> PyErr {
    static CLASS: PyOnceLock<Py<PyType>> = PyOnceLock::new();
    raised(error_class(py, &CLASS, "MalformedSketchError"), code)
}

fn incompatible(py: Python<'_>, message: &str) -> PyErr {
    static CLASS: PyOnceLock<Py<PyType>> = PyOnceLock::new();
    raised(
        error_class(py, &CLASS, "IncompatibleSketchesError"),
        message,
    )
}

fn not_on_ladder(py: Python<'_>, message: &str) -> PyErr {
    static CLASS: PyOnceLock<Py<PyType>> = PyOnceLock::new();
    raised(error_class(py, &CLASS, "NotOnLadderError"), message)
}

/// An instance of `class` built from one text argument, as an error ready to raise.
fn raised(class: PyResult<&Bound<'_, PyType>>, argument: &str) -> PyErr {
    match class.and_then(|class| class.call1((argument,))) {
        Ok(instance) => PyErr::from_value(instance),
        Err(error) => error,
    }
}

/// The Python error for a failure of the Rust port. The messages are the pure package's.
fn port_error(py: Python<'_>, error: Error) -> PyErr {
    port_error_while(py, error, "merge")
}

/// The Python error for a failure of the Rust port in an operation on two sketches, named by
/// `verb` as the pure package's message names it: "merge", "subtract" or "compare".
fn port_error_while(py: Python<'_>, error: Error, verb: &str) -> PyErr {
    match error {
        Error::CountLimit => PyOverflowError::new_err("a bucket count would reach 2^56"),
        Error::TotalOverflow => PyOverflowError::new_err("the total count would exceed 2^63 - 1"),
        Error::Malformed(reason) => malformed(py, reason.code()),
        Error::IncompatibleFactors(a, b) => incompatible(
            py,
            &format!("cannot {verb} scaling factors {a} and {b}: neither divides the other"),
        ),
        Error::SumTooLarge => PyOverflowError::new_err("the sum is too large for a double"),
        Error::NegativeCount => {
            PyValueError::new_err("cannot subtract: a count would go below zero")
        }
        Error::NotOnLadder(_) => not_on_ladder(py, &error.to_string()),
        other => PyValueError::new_err(other.to_string()),
    }
}

// ------------------------------------------------------------------ reading arguments

/// An optional argument: left out, or given as any object. `None` counts as given, so it is
/// refused like any other value of the wrong type instead of standing for the default.
enum Optional<'py> {
    Absent,
    Given(Bound<'py, PyAny>),
}

impl<'py> FromPyObject<'_, 'py> for Optional<'py> {
    type Error = PyErr;

    fn extract(object: Borrowed<'_, 'py, PyAny>) -> PyResult<Self> {
        Ok(Optional::Given(object.to_owned()))
    }
}

/// `type(value).__name__`, for error messages.
fn type_name(value: &Bound<'_, PyAny>) -> String {
    value
        .get_type()
        .name()
        .map(|name| name.to_string_lossy().into_owned())
        .unwrap_or_else(|_| String::from("object"))
}

/// A function of the standard library, imported once.
fn standard<'py>(
    py: Python<'py>,
    cell: &'static PyOnceLock<Py<PyAny>>,
    module: &str,
    name: &str,
) -> PyResult<&'py Bound<'py, PyAny>> {
    cell.import(py, module, name)
}

/// `operator.index(value)`: the whole number an object with `__index__` stands for.
fn index_of<'py>(value: &Bound<'py, PyAny>) -> PyResult<Bound<'py, PyInt>> {
    static INDEX: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
    let whole = standard(value.py(), &INDEX, "operator", "index")?.call1((value,))?;
    Ok(whole.cast_into::<PyInt>()?)
}

/// `value` as a Python `int`. Refuses bool, float and anything else that is not whole.
fn whole_number<'py>(value: &Bound<'py, PyAny>, name: &str) -> PyResult<Bound<'py, PyInt>> {
    if value.is_instance_of::<PyBool>() {
        return Err(PyTypeError::new_err(format!(
            "{name} must be a whole number, not bool"
        )));
    }
    if let Ok(whole) = value.cast::<PyInt>() {
        return Ok(whole.clone());
    }
    index_of(value).map_err(|error| {
        if error.is_instance_of::<PyTypeError>(value.py()) {
            PyTypeError::new_err(format!(
                "{name} must be a whole number, not {}",
                type_name(value)
            ))
        } else {
            error
        }
    })
}

/// `value` as a double. Refuses bool, text and anything else that is not a number. A number too
/// large for a double becomes an infinity, which every caller then refuses as out of range.
fn real_number(value: &Bound<'_, PyAny>, name: &str) -> PyResult<f64> {
    if let Ok(float) = value.cast_exact::<PyFloat>() {
        return Ok(float.value());
    }
    if value.is_instance_of::<PyBool>() || !value.get_type().hasattr("__float__")? {
        return Err(PyTypeError::new_err(format!(
            "{name} must be a number, not {}",
            type_name(value)
        )));
    }
    let py = value.py();
    match py.get_type::<PyFloat>().call1((value,)) {
        Ok(float) => float.extract::<f64>(),
        Err(error) if error.is_instance_of::<PyOverflowError>(py) => Ok(if value.gt(0)? {
            f64::INFINITY
        } else {
            f64::NEG_INFINITY
        }),
        Err(error) => Err(error),
    }
}

/// `repr(value)` of a double, so that messages spell numbers as the pure package does.
fn repr_of(py: Python<'_>, value: f64) -> String {
    PyFloat::new(py, value)
        .repr()
        .map(|text| text.to_string_lossy().into_owned())
        .unwrap_or_else(|_| value.to_string())
}

/// The nearest double to a Python whole number of any size, ties to even.
fn integer_to_double(value: &Bound<'_, PyInt>) -> PyResult<f64> {
    if let Ok(small) = value.extract::<i64>() {
        return Ok(i64_to_f64(small));
    }
    // Too wide for 64 bits. Above 1024 bits it is beyond every double, and a sketch skips it.
    let bits: u64 = value.call_method0("bit_length")?.extract()?;
    if bits > 1024 {
        return Ok(if value.lt(0)? {
            f64::NEG_INFINITY
        } else {
            f64::INFINITY
        });
    }
    // Otherwise it has at most 309 digits, and the port rounds the exact number they spell.
    let digits = value.str()?;
    decimal_str_to_f64(&digits.to_cow()?).map_err(|error| port_error(value.py(), error))
}

/// The nearest double to a `decimal.Decimal`, ties to even. NaN stays NaN and an infinity stays
/// an infinity; a sketch skips both.
fn decimal_object_to_double(value: &Bound<'_, PyAny>) -> PyResult<f64> {
    let parts = value.call_method0("as_tuple")?;
    let negative = parts.getattr("sign")?.is_truthy()?;
    let exponent = parts.getattr("exponent")?;
    if !exponent.is_instance_of::<PyInt>() {
        // 'n' and 'N' mark NaN and 'F' marks an infinity.
        let infinite = exponent.extract::<String>()? == "F";
        return Ok(match (infinite, negative) {
            (false, _) => f64::NAN,
            (true, false) => f64::INFINITY,
            (true, true) => f64::NEG_INFINITY,
        });
    }
    // The decimal's own digits and exponent, spelled as text for the port to round exactly.
    let digits = parts.getattr("digits")?.cast_into::<PyTuple>()?;
    let mut text = String::with_capacity(digits.len() + 24);
    if negative {
        text.push('-');
    }
    for digit in digits.iter() {
        let digit: u8 = digit.extract()?;
        text.push(char::from(b'0' + digit.min(9)));
    }
    text.push('e');
    text.push_str(&exponent.str()?.to_cow()?);
    decimal_str_to_f64(&text).map_err(|error| port_error(value.py(), error))
}

/// The double that a sketch counts for `value`: a `float`, a whole number (an `int` or any
/// object with `__index__`) or a `decimal.Decimal`. Raises `TypeError` for anything else, bool
/// included, so that no value is ever rounded by a rule the specification does not define.
fn to_double(value: &Bound<'_, PyAny>) -> PyResult<f64> {
    if let Ok(float) = value.cast::<PyFloat>() {
        return Ok(float.value());
    }
    if value.is_instance_of::<PyBool>() {
        return Err(PyTypeError::new_err("a sketch counts numbers, not bool"));
    }
    if let Ok(whole) = value.cast::<PyInt>() {
        return integer_to_double(whole);
    }
    static DECIMAL: PyOnceLock<Py<PyType>> = PyOnceLock::new();
    let py = value.py();
    if value.is_instance(DECIMAL.import(py, "decimal", "Decimal")?)? {
        return decimal_object_to_double(value);
    }
    match index_of(value) {
        Ok(whole) => integer_to_double(&whole),
        Err(error) if error.is_instance_of::<PyTypeError>(py) => {
            Err(PyTypeError::new_err(format!(
                "a sketch counts float, int and decimal.Decimal values, not {}",
                type_name(value)
            )))
        }
        Err(error) => Err(error),
    }
}

/// A q that is a number from 0 to 1.
fn checked_quantile(q: &Bound<'_, PyAny>) -> PyResult<f64> {
    let py = q.py();
    let q = real_number(q, "q")?;
    if !(0.0..=1.0).contains(&q) {
        // False for NaN too.
        return Err(PyValueError::new_err(format!(
            "quantile must be from 0 to 1, got {}",
            repr_of(py, q)
        )));
    }
    Ok(q)
}

/// A scaling factor from an argument: a whole number from 1 to 32,768.
fn scaling_factor_from(value: &Bound<'_, PyAny>) -> PyResult<u32> {
    let whole = whole_number(value, "scaling_factor")?;
    match whole.extract::<u32>() {
        Ok(m) if (Core::MIN_SCALING_FACTOR..=Core::MAX_SCALING_FACTOR).contains(&m) => Ok(m),
        _ => Err(PyValueError::new_err(format!(
            "scaling_factor must be from 1 to 32768, got {}",
            whole.str()?.to_string_lossy()
        ))),
    }
}

/// The scaling factor of an accuracy level from an argument: a whole number from 1 to 16.
fn scaling_factor_of_level_from(value: &Bound<'_, PyAny>) -> PyResult<u32> {
    let whole = whole_number(value, "accuracy_level")?;
    whole
        .extract::<u32>()
        .ok()
        .and_then(|level| CoreLadder::scaling_factor_of_level(level).ok())
        .ok_or_else(|| {
            let spelled = whole
                .str()
                .map(|text| text.to_string_lossy().into_owned())
                .unwrap_or_default();
            PyValueError::new_err(format!(
                "accuracy level must be a whole number from 1 to 16, got {spelled} \
                 (a level is not a scaling factor: level L means m = 2^(L - 1))"
            ))
        })
}

/// The smallest scaling factor at least as accurate as an argument asks.
fn scaling_factor_for_accuracy(relative_accuracy: &Bound<'_, PyAny>) -> PyResult<u32> {
    let a = real_number(relative_accuracy, "relative_accuracy")?;
    Core::scaling_factor_for(a).map_err(|_| {
        PyValueError::new_err(format!(
            "relative accuracy must be above 0, below 1 and no finer than the finest \
             sketch allowed (about 0.0000049), got {}",
            repr_of(relative_accuracy.py(), a)
        ))
    })
}

/// The bytes of a `bytes`, `bytearray`, `memoryview` or other bytes-like object.
fn bytes_of(data: &Bound<'_, PyAny>) -> PyResult<Vec<u8>> {
    if data.is_instance_of::<PyString>() {
        return Err(PyTypeError::new_err(
            "from_bytes takes bytes; use from_text for a sketch's text form",
        ));
    }
    if let Ok(bytes) = data.cast::<PyBytes>() {
        return Ok(bytes.as_bytes().to_vec());
    }
    static MEMORYVIEW: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
    let view = standard(data.py(), &MEMORYVIEW, "builtins", "memoryview")?.call1((data,))?;
    let copied = view.call_method0("tobytes")?.cast_into::<PyBytes>()?;
    Ok(copied.as_bytes().to_vec())
}

// ------------------------------------------------------------------ results

/// One of the pure package's result classes, called with its fields in order. Both
/// implementations return the same named tuples.
fn result_of<'py, A>(
    py: Python<'py>,
    cell: &'static PyOnceLock<Py<PyAny>>,
    name: &str,
    fields: A,
) -> PyResult<Bound<'py, PyAny>>
where
    A: pyo3::call::PyCallArgs<'py>,
{
    standard(py, cell, "eulersketch._results", name)?.call1(fields)
}

fn value_with_bounds<'py>(
    py: Python<'py>,
    result: Option<ValueWithBounds>,
) -> PyResult<Option<Bound<'py, PyAny>>> {
    static CLASS: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
    result
        .map(|r| result_of(py, &CLASS, "ValueWithBounds", (r.value, r.lower, r.upper)))
        .transpose()
}

/// The other sketch of a subtraction or a test, or the pure package's `TypeError`.
fn other_sketch<'a, 'py>(
    other: &'a Bound<'py, PyAny>,
    refusal: &str,
) -> PyResult<&'a Bound<'py, PyEulerSketch>> {
    other
        .cast::<PyEulerSketch>()
        .map_err(|_| PyTypeError::new_err(format!("{refusal}, not {}", type_name(other))))
}

// ------------------------------------------------------------------ the two classes

/// EulerSketch v1: a relative-error quantile sketch with exact merges and one canonical
/// byte format. This is the general class, which accepts any whole scaling factor m from 1 to
/// 32,768. ``LadderEulerSketch`` is the class most users want, and takes an accuracy level
/// instead.
///
/// Three terms describe one thing, a sketch's maximum relative error (see "Accuracy
/// vocabulary" in docs/SPEC.md). The *scaling factor* m is what the bytes store and what this
/// class takes. The *accuracy* is the error itself as a number, such as 0.01. The *accuracy
/// level* is a whole number from 1 to 16 that names the ladder of factors that are powers of
/// two: level L means m = 2^(L - 1), and level 5 is m = 16, about 1%.
///
/// ``scaling_factor`` must be given by name. It is not an accuracy level; to create a sketch
/// from a level, use ``LadderEulerSketch(accuracy_level=...)``.
///
/// This is the compiled implementation. Its bytes and its quantiles are identical to those of
/// the pure Python one and of every other implementation.
///
/// A sketch is not safe to change from several threads at once.
#[pyclass(name = "EulerSketch", module = "eulersketch", subclass)]
struct PyEulerSketch {
    inner: Core,
}

/// A new object of class `cls` holding `inner`. `cls` is one of the two classes here or a
/// subclass a user wrote, and a ladder class takes only a sketch that is on the ladder.
fn instance_of<'py>(cls: &Bound<'py, PyType>, inner: Core) -> PyResult<Bound<'py, PyAny>> {
    let py = cls.py();
    let ladder = cls.is_subclass_of::<PyLadderEulerSketch>()?;
    if ladder && inner.accuracy_level().is_none() {
        return Err(port_error(py, Error::NotOnLadder(inner.scaling_factor())));
    }
    if cls.is(py.get_type::<PyEulerSketch>()) {
        return Ok(Bound::new(py, PyEulerSketch { inner })?.into_any());
    }
    if cls.is(py.get_type::<PyLadderEulerSketch>()) {
        let both =
            PyClassInitializer::from(PyEulerSketch { inner }).add_subclass(PyLadderEulerSketch);
        return Ok(Bound::new(py, both)?.into_any());
    }
    // A subclass: an empty object of that class, as the pure package makes one, then its state.
    let object = cls.call_method1("__new__", (cls,))?;
    object.cast::<PyEulerSketch>()?.try_borrow_mut()?.inner = inner;
    Ok(object)
}

#[pymethods]
impl PyEulerSketch {
    /// The smallest scaling factor, 1 (about 16%).
    #[classattr]
    const MIN_SCALING_FACTOR: u32 = Core::MIN_SCALING_FACTOR;
    /// The largest scaling factor, 32,768 (about 0.0005%).
    #[classattr]
    const MAX_SCALING_FACTOR: u32 = Core::MAX_SCALING_FACTOR;
    /// m = 16, about 1% relative accuracy.
    #[classattr]
    const DEFAULT_SCALING_FACTOR: u32 = Core::DEFAULT_SCALING_FACTOR;

    /// A sketch changes, so it cannot be a dict key or a set member.
    #[classattr]
    const __hash__: Option<Py<PyAny>> = None;

    #[new]
    #[pyo3(signature = (*, scaling_factor=Optional::Absent), text_signature = "(*, scaling_factor=16)")]
    fn new(scaling_factor: Optional<'_>) -> PyResult<Self> {
        let m = match scaling_factor {
            Optional::Given(value) => scaling_factor_from(&value)?,
            Optional::Absent => Core::DEFAULT_SCALING_FACTOR,
        };
        let inner = Core::new(m).map_err(|error| PyValueError::new_err(error.to_string()))?;
        Ok(PyEulerSketch { inner })
    }

    // -------------------------------------------------------------- choosing a factor

    /// The smallest scaling factor m from 1 to 32,768 whose own accuracy is at most
    /// ``relative_accuracy``, so the accuracy a sketch reports maps back to its own factor.
    ///
    /// Raises ``ValueError`` if the accuracy is NaN, 0 or less, 1 or more, or finer than the
    /// finest sketch allowed. The request is never clamped.
    #[staticmethod]
    fn scaling_factor_for(relative_accuracy: &Bound<'_, PyAny>) -> PyResult<u32> {
        scaling_factor_for_accuracy(relative_accuracy)
    }

    /// An empty sketch with the smallest m that is at least as accurate as requested.
    #[classmethod]
    fn for_accuracy<'py>(
        cls: &Bound<'py, PyType>,
        relative_accuracy: &Bound<'py, PyAny>,
    ) -> PyResult<Bound<'py, PyAny>> {
        let named = PyDict::new(cls.py());
        named.set_item(
            "scaling_factor",
            scaling_factor_for_accuracy(relative_accuracy)?,
        )?;
        cls.call((), Some(&named))
    }

    // -------------------------------------------------------------- settings and size

    /// The scaling factor m. A merge with a coarser sketch lowers it.
    #[getter]
    fn scaling_factor(&self) -> u32 {
        self.inner.scaling_factor()
    }

    /// The relative accuracy (gamma - 1) / (gamma + 1), such as 0.0099997 at level 5.
    #[getter]
    fn relative_accuracy(&self) -> f64 {
        self.inner.relative_accuracy()
    }

    /// The accuracy level, 1 to 16, when the scaling factor is a power of two: level L
    /// means m = 2^(L - 1). ``None`` for any other factor, which has no level.
    #[getter]
    fn accuracy_level(&self) -> Option<u32> {
        self.inner.accuracy_level()
    }

    /// The total number of values counted. It never exceeds 2^63 - 1.
    #[getter]
    fn count(&self) -> u64 {
        self.inner.count()
    }

    /// Whether the sketch holds no values.
    #[getter]
    fn is_empty(&self) -> bool {
        self.inner.is_empty()
    }

    // -------------------------------------------------------------- adding

    /// Adds a value, ``count`` times.
    ///
    /// ``value`` is a ``float``, a whole number (an ``int`` or an object with ``__index__``)
    /// or a ``decimal.Decimal``. Whole numbers and decimals count as the nearest double to
    /// their exact value, ties to even. NaN, infinities and numbers too large for a double
    /// are skipped. Any other type raises ``TypeError``.
    ///
    /// A ``count`` of 0 adds nothing, and a negative one raises ``ValueError``. Raises
    /// ``OverflowError``, leaving the sketch unchanged, if a bucket would reach 2^56 or the
    /// total would exceed 2^63 - 1.
    #[pyo3(signature = (value, count=Optional::Absent), text_signature = "($self, value, count=1)")]
    fn add(slf: &Bound<'_, Self>, value: &Bound<'_, PyAny>, count: Optional<'_>) -> PyResult<()> {
        let py = slf.py();
        let times = match count {
            Optional::Absent => 1,
            Optional::Given(count) => {
                let whole = whole_number(&count, "count")?;
                match whole.extract::<u64>() {
                    Ok(times) => times,
                    Err(_) if whole.lt(0)? => {
                        return Err(PyValueError::new_err(format!(
                            "count must not be negative, got {}",
                            whole.str()?.to_string_lossy()
                        )));
                    }
                    // Beyond 64 bits, so beyond every limit: the port refuses it just the same.
                    Err(_) => u64::MAX,
                }
            }
        };
        // A value of the wrong type is refused even when the count is 0.
        let double = to_double(value)?;
        slf.try_borrow_mut()?
            .inner
            .add_n(double, times)
            .map_err(|error| port_error(py, error))
    }

    /// Adds every value of an iterable, each as ``add`` would.
    ///
    /// If a value raises an error, the values before it stay added.
    fn add_many(slf: &Bound<'_, Self>, values: &Bound<'_, PyAny>) -> PyResult<()> {
        let py = slf.py();
        for value in values.try_iter()? {
            let double = to_double(&value?)?;
            slf.try_borrow_mut()?
                .inner
                .add(double)
                .map_err(|error| port_error(py, error))?;
        }
        Ok(())
    }

    // -------------------------------------------------------------- merging and copying

    /// Merges ``other`` into this sketch, in place. ``other`` is not changed.
    ///
    /// One scaling factor must be a whole multiple of the other. The result keeps the coarser
    /// (smaller) factor, so this sketch's factor drops when ``other`` is coarser.
    ///
    /// Raises ``IncompatibleSketchesError`` if neither factor divides the other, and
    /// ``OverflowError`` if a count would reach 2^56 or the total would exceed 2^63 - 1. On
    /// any error this sketch is left unchanged.
    fn merge(slf: &Bound<'_, Self>, other: &Bound<'_, PyAny>) -> PyResult<()> {
        let py = slf.py();
        let Ok(other) = other.cast::<PyEulerSketch>() else {
            return Err(PyTypeError::new_err(format!(
                "can only merge another sketch, not {}",
                type_name(other)
            )));
        };
        let merged = if slf.is(other) {
            // A sketch merged into itself: every count doubles.
            let same = slf.try_borrow()?.inner.clone();
            slf.try_borrow_mut()?.inner.merge(&same)
        } else {
            let other = other.try_borrow()?;
            slf.try_borrow_mut()?.inner.merge(&other.inner)
        };
        merged.map_err(|error| port_error(py, error))
    }

    /// An independent copy of this sketch.
    fn copy<'py>(slf: &Bound<'py, Self>) -> PyResult<Bound<'py, PyAny>> {
        let inner = slf.try_borrow()?.inner.clone();
        instance_of(&slf.get_type(), inner)
    }

    // -------------------------------------------------------------- querying

    /// The value at quantile q, such as 0.5 for the median, or ``None`` for a sketch with
    /// no values. The result is within the sketch's relative accuracy of the true quantile.
    ///
    /// Raises ``ValueError`` if q is NaN or outside 0 to 1, even for an empty sketch.
    fn quantile(slf: &Bound<'_, Self>, q: &Bound<'_, PyAny>) -> PyResult<Option<f64>> {
        let q = checked_quantile(q)?;
        slf.try_borrow()?
            .inner
            .quantile(q)
            .map_err(|error| port_error(slf.py(), error))
    }

    /// The values at several quantiles, as a list in the order given.
    ///
    /// Every q is checked before any is answered, so one invalid q fails the whole call. An
    /// empty sketch gives ``None`` in every position.
    fn quantiles(slf: &Bound<'_, Self>, qs: &Bound<'_, PyAny>) -> PyResult<Vec<Option<f64>>> {
        let mut checked = Vec::new();
        for q in qs.try_iter()? {
            checked.push(checked_quantile(&q?)?);
        }
        slf.try_borrow()?
            .inner
            .quantiles(&checked)
            .map_err(|error| port_error(slf.py(), error))
    }

    // -------------------------------------------------------------- bounds

    /// The certain range that holds the rank of ``value``, the fraction of this sketch's
    /// values at or below it, as a ``RankBounds(lower, upper)``. ``None`` for a sketch with no
    /// values. Minus infinity gives 0 and 0, and plus infinity gives 1 and 1.
    ///
    /// The bounds are certain, but nothing is promised about how far apart they are: the gap
    /// is the share of all values that fell in the value's own bucket.
    ///
    /// Raises ``ValueError`` if ``value`` is NaN, even for an empty sketch.
    fn rank_bounds<'py>(
        slf: &Bound<'py, Self>,
        value: &Bound<'py, PyAny>,
    ) -> PyResult<Option<Bound<'py, PyAny>>> {
        static CLASS: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
        let py = slf.py();
        let x = real_number(value, "value")?;
        if x.is_nan() {
            return Err(PyValueError::new_err("value must not be NaN"));
        }
        let bounds = slf
            .try_borrow()?
            .inner
            .rank_bounds(x)
            .map_err(|error| port_error(py, error))?;
        bounds
            .map(|b| result_of(py, &CLASS, "RankBounds", (b.lower, b.upper)))
            .transpose()
    }

    /// The certain range that holds the number of values v with ``low < v <= high``, as a
    /// ``CountBounds(lower, upper)`` of whole numbers. Minus and plus infinity mean no limit on
    /// that side. An empty sketch gives 0 and 0.
    ///
    /// Raises ``ValueError`` if a threshold is NaN or ``low`` is above ``high``.
    fn count_between_bounds<'py>(
        slf: &Bound<'py, Self>,
        low: &Bound<'py, PyAny>,
        high: &Bound<'py, PyAny>,
    ) -> PyResult<Bound<'py, PyAny>> {
        static CLASS: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
        let py = slf.py();
        let low = real_number(low, "low")?;
        let high = real_number(high, "high")?;
        if low.is_nan() || high.is_nan() {
            return Err(PyValueError::new_err("low and high must not be NaN"));
        }
        if low > high {
            return Err(PyValueError::new_err(format!(
                "low must not be above high, got {} and {}",
                repr_of(py, low),
                repr_of(py, high)
            )));
        }
        let bounds = slf
            .try_borrow()?
            .inner
            .count_between_bounds(low, high)
            .map_err(|error| port_error(py, error))?;
        result_of(py, &CLASS, "CountBounds", (bounds.lower, bounds.upper))
    }

    /// The value at quantile q with the bounds on that value and on its rank, as a
    /// ``QuantileWithBounds(value, value_lower, value_upper, rank_lower, rank_upper)``, or
    /// ``None`` for a sketch with no values. The value is exactly what ``quantile`` returns.
    ///
    /// Raises ``ValueError`` if q is NaN or outside 0 to 1, even for an empty sketch.
    fn quantile_with_bounds<'py>(
        slf: &Bound<'py, Self>,
        q: &Bound<'py, PyAny>,
    ) -> PyResult<Option<Bound<'py, PyAny>>> {
        static CLASS: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
        let py = slf.py();
        let q = checked_quantile(q)?;
        let result = slf
            .try_borrow()?
            .inner
            .quantile_with_bounds(q)
            .map_err(|error| port_error(py, error))?;
        result
            .map(|r| {
                let fields = (
                    r.value,
                    r.value_lower,
                    r.value_upper,
                    r.rank_lower,
                    r.rank_upper,
                );
                result_of(py, &CLASS, "QuantileWithBounds", fields)
            })
            .transpose()
    }

    // -------------------------------------------------------------- sum and mean

    /// The estimated sum of the values, or ``None`` for a sketch with no values: the exact
    /// sum of every bucket's count times the value reported for that bucket, rounded once to
    /// the nearest double. It is an estimate within the sketch's relative accuracy for values
    /// of one sign, not an exact total.
    ///
    /// Raises ``OverflowError`` if the sum is too large for a double.
    fn sum(slf: &Bound<'_, Self>) -> PyResult<Option<f64>> {
        slf.try_borrow()?
            .inner
            .sum()
            .map_err(|error| port_error(slf.py(), error))
    }

    /// The estimated mean of the values, or ``None`` for a sketch with no values: the exact
    /// sum of ``sum`` divided by the count, rounded once to the nearest double. It never
    /// overflows.
    fn mean(slf: &Bound<'_, Self>) -> PyResult<Option<f64>> {
        Ok(slf.try_borrow()?.inner.mean())
    }

    /// The estimated sum with a lower and an upper bound that always contain the true sum,
    /// as a ``ValueWithBounds(value, lower, upper)``, or ``None`` for a sketch with no values.
    ///
    /// Raises ``OverflowError`` if the sum or a bound is too large for a double.
    fn sum_with_bounds<'py>(slf: &Bound<'py, Self>) -> PyResult<Option<Bound<'py, PyAny>>> {
        let py = slf.py();
        let result = slf
            .try_borrow()?
            .inner
            .sum_with_bounds()
            .map_err(|error| port_error(py, error))?;
        value_with_bounds(py, result)
    }

    /// The estimated mean with a lower and an upper bound that always contain the true
    /// mean, as a ``ValueWithBounds(value, lower, upper)``, or ``None`` for a sketch with no
    /// values.
    fn mean_with_bounds<'py>(slf: &Bound<'py, Self>) -> PyResult<Option<Bound<'py, PyAny>>> {
        let result = slf.try_borrow()?.inner.mean_with_bounds();
        value_with_bounds(slf.py(), result)
    }

    // -------------------------------------------------------------- subtracting

    /// Removes ``other``'s counts from this sketch, in place: the inverse of ``merge``.
    /// ``other`` is not changed.
    ///
    /// One scaling factor must be a whole multiple of the other. The result keeps the coarser
    /// (smaller) factor, so this sketch's factor drops when ``other`` is coarser.
    ///
    /// The sketch holds counts, not values, so this cannot tell whether ``other`` was ever
    /// merged in: it succeeds whenever every count is large enough.
    ///
    /// Raises ``IncompatibleSketchesError`` if neither factor divides the other,
    /// ``OverflowError`` if folding the finer sketch would take a count to 2^56, and
    /// ``ValueError`` if a count would go below zero. On any error this sketch is left
    /// unchanged.
    fn subtract(slf: &Bound<'_, Self>, other: &Bound<'_, PyAny>) -> PyResult<()> {
        let py = slf.py();
        let other = other_sketch(other, "can only subtract another sketch")?;
        let subtracted = if slf.is(other) {
            // A sketch taken out of itself: nothing is left.
            let same = slf.try_borrow()?.inner.clone();
            slf.try_borrow_mut()?.inner.subtract(&same)
        } else {
            let other = other.try_borrow()?;
            slf.try_borrow_mut()?.inner.subtract(&other.inner)
        };
        subtracted.map_err(|error| port_error_while(py, error, "subtract"))
    }

    // -------------------------------------------------------------- two-sample tests

    /// The Mann-Whitney test of this sketch, A, against ``other``, B: whether A's values
    /// tend to be larger. Returns a ``MannWhitneyResult(probability, probability_lower,
    /// probability_upper, p_value)``, or ``None`` if either sketch has no values.
    ///
    /// ``probability`` is the share of pairs, one value from each sketch, in which A's value
    /// is the larger, with a tie counted as half. A pair of values in one bucket counts as a
    /// tie, and the two bounds are what the share would be if every tie went one way.
    /// ``p_value`` is two-sided, and ``None`` when every value of both sketches is in one
    /// bucket. The finer sketch is folded to the coarser factor first; neither is changed.
    ///
    /// Raises ``IncompatibleSketchesError`` if neither scaling factor divides the other, and
    /// ``OverflowError`` if folding the finer sketch would take a count to 2^56.
    fn mann_whitney<'py>(
        slf: &Bound<'py, Self>,
        other: &Bound<'py, PyAny>,
    ) -> PyResult<Option<Bound<'py, PyAny>>> {
        static CLASS: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
        let py = slf.py();
        let other = other_sketch(other, "can only compare with another sketch")?;
        let result = slf
            .try_borrow()?
            .inner
            .mann_whitney(&other.try_borrow()?.inner)
            .map_err(|error| port_error_while(py, error, "compare"))?;
        result
            .map(|r| {
                let fields = (
                    r.probability,
                    r.probability_lower,
                    r.probability_upper,
                    r.p_value,
                );
                result_of(py, &CLASS, "MannWhitneyResult", fields)
            })
            .transpose()
    }

    /// The threshold test of this sketch, A, against ``other``, B: whether the share of
    /// values above ``threshold`` differs. Returns a ``ThresholdTestResult(share_a, share_b,
    /// p_value)``, or ``None`` if either sketch has no values.
    ///
    /// The split is at the top of the threshold's bucket, so values in the threshold's own
    /// bucket count as not above. ``p_value`` is two-sided, and ``None`` when every value of
    /// both sketches is on one side of the split. The finer sketch is folded to the coarser
    /// factor first; neither is changed.
    ///
    /// Raises ``IncompatibleSketchesError`` if neither scaling factor divides the other,
    /// ``ValueError`` if ``threshold`` is NaN, and ``OverflowError`` if folding the finer
    /// sketch would take a count to 2^56.
    fn threshold_test<'py>(
        slf: &Bound<'py, Self>,
        other: &Bound<'py, PyAny>,
        threshold: &Bound<'py, PyAny>,
    ) -> PyResult<Option<Bound<'py, PyAny>>> {
        static CLASS: PyOnceLock<Py<PyAny>> = PyOnceLock::new();
        let py = slf.py();
        let other = other_sketch(other, "can only compare with another sketch")?;
        // The factors are checked before the threshold is read, as the pure package does, and
        // reading the threshold may run Python code, so no sketch is borrowed meanwhile.
        let (a, b) = (
            slf.try_borrow()?.inner.scaling_factor(),
            other.try_borrow()?.inner.scaling_factor(),
        );
        if a % b != 0 && b % a != 0 {
            return Err(port_error_while(
                py,
                Error::IncompatibleFactors(a, b),
                "compare",
            ));
        }
        let x = real_number(threshold, "threshold")?;
        if x.is_nan() {
            return Err(PyValueError::new_err("threshold must not be NaN"));
        }
        let result = slf
            .try_borrow()?
            .inner
            .threshold_test(&other.try_borrow()?.inner, x)
            .map_err(|error| port_error_while(py, error, "compare"))?;
        result
            .map(|r| {
                result_of(
                    py,
                    &CLASS,
                    "ThresholdTestResult",
                    (r.share_a, r.share_b, r.p_value),
                )
            })
            .transpose()
    }

    // -------------------------------------------------------------- bytes and text

    /// This sketch in its canonical byte form: the same sketch always gives the same
    /// bytes, in every implementation.
    fn to_bytes<'py>(&self, py: Python<'py>) -> Bound<'py, PyBytes> {
        PyBytes::new(py, &self.inner.encode())
    }

    /// Reads a sketch from its bytes: ``bytes``, ``bytearray``, ``memoryview`` or any other
    /// bytes-like object. Well-formed but non-canonical bytes are accepted.
    ///
    /// Raises ``MalformedSketchError`` if the bytes are not a well-formed v1 sketch.
    #[classmethod]
    fn from_bytes<'py>(
        cls: &Bound<'py, PyType>,
        data: &Bound<'py, PyAny>,
    ) -> PyResult<Bound<'py, PyAny>> {
        let bytes = bytes_of(data)?;
        let inner = Core::decode(&bytes).map_err(|error| port_error(cls.py(), error))?;
        instance_of(cls, inner)
    }

    /// This sketch's text form, for copying between engines and languages: the canonical
    /// bytes in standard Base64 with padding, on one line.
    fn to_text(&self) -> String {
        self.inner.to_text()
    }

    /// Reads a sketch from its text form. Spaces and line breaks are ignored; what remains
    /// must be padded standard Base64, and the bytes it holds are read as ``from_bytes`` reads
    /// them.
    ///
    /// Raises ``MalformedSketchError`` if the text is not Base64 or the bytes are not a
    /// well-formed v1 sketch.
    #[classmethod]
    fn from_text<'py>(
        cls: &Bound<'py, PyType>,
        text: &Bound<'py, PyAny>,
    ) -> PyResult<Bound<'py, PyAny>> {
        let py = cls.py();
        let Ok(text) = text.cast::<PyString>() else {
            return Err(PyTypeError::new_err(format!(
                "a sketch's text form is a str, not {}",
                type_name(text)
            )));
        };
        // Text that is not even valid Unicode, such as a lone surrogate, is not Base64.
        let text = text.to_cow().map_err(|_| malformed(py, "text"))?;
        let inner = Core::from_text(&text).map_err(|error| port_error(py, error))?;
        instance_of(cls, inner)
    }

    // -------------------------------------------------------------- standard Python behaviour

    /// Two sketches are equal when they have the same scaling factor and the same counts,
    /// which is exactly when they have the same bytes.
    fn __eq__(slf: &Bound<'_, Self>, other: &Bound<'_, PyAny>) -> PyResult<Py<PyAny>> {
        let py = slf.py();
        let Ok(other) = other.cast::<PyEulerSketch>() else {
            return Ok(py.NotImplemented());
        };
        let equal = slf.is(other) || slf.try_borrow()?.inner == other.try_borrow()?.inner;
        Ok(PyBool::new(py, equal).to_owned().into_any().unbind())
    }

    fn __repr__(slf: &Bound<'_, Self>) -> PyResult<String> {
        let sketch = slf.try_borrow()?;
        Ok(format!(
            "{}(scaling_factor={}, count={})",
            type_name(slf.as_any()),
            sketch.inner.scaling_factor(),
            sketch.inner.count()
        ))
    }

    fn __bytes__<'py>(&self, py: Python<'py>) -> Bound<'py, PyBytes> {
        self.to_bytes(py)
    }

    fn __copy__<'py>(slf: &Bound<'py, Self>) -> PyResult<Bound<'py, PyAny>> {
        Self::copy(slf)
    }

    fn __deepcopy__<'py>(
        slf: &Bound<'py, Self>,
        _memo: &Bound<'py, PyAny>,
    ) -> PyResult<Bound<'py, PyAny>> {
        Self::copy(slf)
    }

    /// Pickles as the shared byte format, read back by the public ``from_bytes``. A pickle
    /// written by either implementation is read by the other.
    fn __reduce__<'py>(
        slf: &Bound<'py, Self>,
    ) -> PyResult<(Bound<'py, PyAny>, (Bound<'py, PyBytes>,))> {
        let py = slf.py();
        let bytes = slf.try_borrow()?.to_bytes(py);
        Ok((slf.get_type().getattr("from_bytes")?, (bytes,)))
    }
}

/// An ``EulerSketch`` on the ladder of accuracy levels, the class most users want. It is
/// created from an *accuracy level*, a whole number from 1 to 16, never from a scaling factor.
/// Each level is twice as accurate as the one before:
///
/// ==============  ==============  ==============  ==============
/// Accuracy level  Relative error  Accuracy level  Relative error
/// ==============  ==============  ==============  ==============
/// 1               about 16%       9               about 0.0625%
/// 2               about 8%        10              about 0.031%
/// 3               about 4%        11              about 0.016%
/// 4               about 2%        12              about 0.0078%
/// 5 (default)     about 1%        13              about 0.0039%
/// 6               about 0.5%      14              about 0.002%
/// 7               about 0.25%     15              about 0.001%
/// 8               about 0.125%    16              about 0.0005%
/// ==============  ==============  ==============  ==============
///
/// The level is not the scaling factor m that the bytes store: level L means m = 2^(L - 1), so
/// the default level 5 is m = 16, and level 16 is the finest level, not m = 16. Every level's
/// factor divides the next one's, so any two ladder sketches merge, and the result takes the
/// coarser (lower) level.
///
/// ``accuracy_level`` must be given by name::
///
///     sketch = LadderEulerSketch(accuracy_level=5)   # about 1%
///     sketch.add_many([12.5, 14.0, 13.2, 250.0])
///     median = sketch.quantile(0.5)
#[pyclass(name = "LadderEulerSketch", module = "eulersketch", extends = PyEulerSketch, subclass)]
struct PyLadderEulerSketch;

#[pymethods]
impl PyLadderEulerSketch {
    /// The lowest (coarsest) accuracy level, 1 (about 16%).
    #[classattr]
    const MIN_ACCURACY_LEVEL: u32 = CoreLadder::MIN_ACCURACY_LEVEL;
    /// The highest (finest) accuracy level, 16 (about 0.0005%).
    #[classattr]
    const MAX_ACCURACY_LEVEL: u32 = CoreLadder::MAX_ACCURACY_LEVEL;
    /// Level 5: m = 16, about 1% relative accuracy.
    #[classattr]
    const DEFAULT_ACCURACY_LEVEL: u32 = CoreLadder::DEFAULT_ACCURACY_LEVEL;

    #[new]
    #[pyo3(signature = (*, accuracy_level=Optional::Absent), text_signature = "(*, accuracy_level=5)")]
    fn new(accuracy_level: Optional<'_>) -> PyResult<PyClassInitializer<Self>> {
        let m = match accuracy_level {
            Optional::Given(value) => scaling_factor_of_level_from(&value)?,
            Optional::Absent => Core::DEFAULT_SCALING_FACTOR,
        };
        let inner = Core::new(m).map_err(|error| PyValueError::new_err(error.to_string()))?;
        Ok(PyClassInitializer::from(PyEulerSketch { inner }).add_subclass(PyLadderEulerSketch))
    }

    // -------------------------------------------------------------- levels

    /// The scaling factor of an accuracy level: m = 2^(L - 1).
    ///
    /// Raises ``ValueError`` if the level is outside 1 to 16.
    #[staticmethod]
    fn scaling_factor_of_level(accuracy_level: &Bound<'_, PyAny>) -> PyResult<u32> {
        scaling_factor_of_level_from(accuracy_level)
    }

    /// The relative accuracy of an accuracy level, such as 0.0099997 for level 5.
    ///
    /// Raises ``ValueError`` if the level is outside 1 to 16.
    #[staticmethod]
    fn accuracy_of_level(accuracy_level: &Bound<'_, PyAny>) -> PyResult<f64> {
        let m = scaling_factor_of_level_from(accuracy_level)?;
        // The level of a power of two m is one more than its count of trailing zero bits.
        CoreLadder::accuracy_of_level(m.trailing_zeros() + 1)
            .map_err(|error| PyValueError::new_err(error.to_string()))
    }

    /// The lowest accuracy level whose own accuracy is at most ``relative_accuracy``.
    ///
    /// Raises ``ValueError`` for the same requests as ``EulerSketch.scaling_factor_for``.
    #[staticmethod]
    fn accuracy_level_for(relative_accuracy: &Bound<'_, PyAny>) -> PyResult<u32> {
        let m = scaling_factor_for_accuracy(relative_accuracy)?;
        // The level of the smallest power of two at or above m.
        Ok(m.next_power_of_two().trailing_zeros() + 1)
    }

    /// An empty sketch at the lowest level that is at least as accurate as requested.
    #[classmethod]
    fn for_accuracy<'py>(
        cls: &Bound<'py, PyType>,
        relative_accuracy: &Bound<'py, PyAny>,
    ) -> PyResult<Bound<'py, PyAny>> {
        let named = PyDict::new(cls.py());
        named.set_item(
            "accuracy_level",
            Self::accuracy_level_for(relative_accuracy)?,
        )?;
        cls.call((), Some(&named))
    }

    // -------------------------------------------------------------- staying on the ladder

    /// Merges ``other`` into this sketch, in place. Any two ladder sketches merge, and the
    /// result takes the coarser (lower) accuracy level. ``other`` is not changed.
    ///
    /// ``other`` may be any sketch whose scaling factor is on the ladder. Raises
    /// ``NotOnLadderError`` for one that is not, so a ladder sketch never leaves the ladder,
    /// and ``OverflowError`` if a count would reach 2^56 or the total would exceed 2^63 - 1.
    fn merge(slf: &Bound<'_, Self>, other: &Bound<'_, PyAny>) -> PyResult<()> {
        if let Ok(sketch) = other.cast::<PyEulerSketch>() {
            let m = sketch.try_borrow()?.inner.scaling_factor();
            if !m.is_power_of_two() {
                return Err(not_on_ladder(
                    slf.py(),
                    &format!(
                        "a ladder sketch merges only sketches whose scaling factor is a power \
                         of two, got {m}"
                    ),
                ));
            }
        }
        PyEulerSketch::merge(slf.as_super(), other)
    }

    /// Removes ``other``'s counts from this sketch, in place: the inverse of ``merge``. The
    /// result takes the coarser (lower) accuracy level. ``other`` is not changed.
    ///
    /// ``other`` may be any sketch whose scaling factor is on the ladder. Raises
    /// ``NotOnLadderError`` for one that is not, so a ladder sketch never leaves the ladder,
    /// ``OverflowError`` if folding the finer sketch would take a count to 2^56, and
    /// ``ValueError`` if a count would go below zero.
    fn subtract(slf: &Bound<'_, Self>, other: &Bound<'_, PyAny>) -> PyResult<()> {
        if let Ok(sketch) = other.cast::<PyEulerSketch>() {
            let m = sketch.try_borrow()?.inner.scaling_factor();
            if !m.is_power_of_two() {
                return Err(not_on_ladder(
                    slf.py(),
                    &format!(
                        "a ladder sketch subtracts only sketches whose scaling factor is a \
                         power of two, got {m}"
                    ),
                ));
            }
        }
        PyEulerSketch::subtract(slf.as_super(), other)
    }

    fn __repr__(slf: &Bound<'_, Self>) -> PyResult<String> {
        let sketch = slf.as_super().try_borrow()?;
        let level = match sketch.inner.accuracy_level() {
            Some(level) => level.to_string(),
            None => String::from("None"),
        };
        Ok(format!(
            "{}(accuracy_level={}, count={})",
            type_name(slf.as_any()),
            level,
            sketch.inner.count()
        ))
    }
}

// ------------------------------------------------------------------ for the tests

/// The double a sketch counts for a value, or raises ``TypeError`` as ``add`` would. The tests
/// use it to compare conversions with the pure package bit for bit.
#[pyfunction]
fn _to_double(value: &Bound<'_, PyAny>) -> PyResult<f64> {
    to_double(value)
}

/// The Rust port's fdlibm ``log``, for the conformance suite's math vectors.
#[pyfunction]
fn _log(x: f64) -> f64 {
    fdlibm::log(x)
}

/// The Rust port's fdlibm ``exp``, for the conformance suite's math vectors.
#[pyfunction]
fn _exp(x: f64) -> f64 {
    fdlibm::exp(x)
}

/// The Rust port's fdlibm ``erfc``, for the conformance suite's math vectors.
#[pyfunction]
fn _erfc(x: f64) -> f64 {
    fdlibm::erfc(x)
}

/// The compiled implementation of the ``eulersketch`` package. Import ``eulersketch``, not
/// this module: it uses these classes when this module is installed.
#[pymodule]
fn _eulersketch_native(module: &Bound<'_, PyModule>) -> PyResult<()> {
    module.add("__version__", VERSION)?;
    module.add_class::<PyEulerSketch>()?;
    module.add_class::<PyLadderEulerSketch>()?;
    module.add_function(wrap_pyfunction!(_to_double, module)?)?;
    module.add_function(wrap_pyfunction!(_log, module)?)?;
    module.add_function(wrap_pyfunction!(_exp, module)?)?;
    module.add_function(wrap_pyfunction!(_erfc, module)?)?;
    Ok(())
}
