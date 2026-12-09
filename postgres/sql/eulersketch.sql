-- EulerSketch for PostgreSQL: the eulersketch type and the twenty-two euler_sketch_ and euler_approx_ functions of
-- docs/SPEC.md, "Engine integration". Written by hand; src/*.rs holds the functions it names.

-- ---------------------------------------------------------------------------------------------
-- The type. An eulersketch is a sketch's canonical bytes, stored like a bytea. Its text form is
-- the spec's: standard Base64 on one line.
-- ---------------------------------------------------------------------------------------------

CREATE TYPE eulersketch;

CREATE FUNCTION eulersketch_in(cstring) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'eulersketch_in_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE FUNCTION eulersketch_out(eulersketch) RETURNS cstring
    AS 'MODULE_PATHNAME', 'eulersketch_out_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE FUNCTION eulersketch_recv(internal) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'eulersketch_recv_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE FUNCTION eulersketch_send(eulersketch) RETURNS bytea
    AS 'MODULE_PATHNAME', 'eulersketch_send_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE TYPE eulersketch (
    INPUT = eulersketch_in,
    OUTPUT = eulersketch_out,
    RECEIVE = eulersketch_recv,
    SEND = eulersketch_send,
    INTERNALLENGTH = VARIABLE,
    ALIGNMENT = int4,
    STORAGE = extended
);

COMMENT ON TYPE eulersketch IS
    'A quantile sketch: a compact summary of the distribution of a set of numbers, which answers quantile queries such as the median or the 99th percentile within a fixed relative error and merges exactly with other sketches. Stored in the EulerSketch v1 format; shown as Base64.';

-- From bytea: checks the bytes and stores them in canonical form. To bytea: the same bytes.
-- Both casts apply on assignment, so a bytea goes into an eulersketch column without a cast
-- written out, and never silently inside an expression.
CREATE FUNCTION eulersketch(bytea) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'eulersketch_from_bytea_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE CAST (bytea AS eulersketch) WITH FUNCTION eulersketch(bytea) AS ASSIGNMENT;
CREATE CAST (eulersketch AS bytea) WITHOUT FUNCTION AS ASSIGNMENT;

-- ---------------------------------------------------------------------------------------------
-- Scalar functions. These are STRICT: a NULL argument gives NULL.
-- ---------------------------------------------------------------------------------------------

CREATE FUNCTION euler_sketch_merge(eulersketch, eulersketch) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'euler_sketch_merge_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_merge(eulersketch, eulersketch) IS
    'Merges two sketches. One scaling factor must divide the other; the result keeps the coarser.';

CREATE FUNCTION euler_sketch_quantile(eulersketch, double precision) RETURNS double precision
    AS 'MODULE_PATHNAME', 'euler_sketch_quantile_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_quantile(eulersketch, double precision) IS
    'The value at quantile q, from 0 to 1, such as 0.5 for the median. NULL for an empty sketch.';

CREATE FUNCTION euler_sketch_quantiles(eulersketch, double precision[]) RETURNS double precision[]
    AS 'MODULE_PATHNAME', 'euler_sketch_quantiles_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_quantiles(eulersketch, double precision[]) IS
    'Several quantiles in one decode, in the order asked. A NULL element gives NULL in its place.';

CREATE FUNCTION euler_sketch_count(eulersketch) RETURNS bigint
    AS 'MODULE_PATHNAME', 'euler_sketch_count_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_count(eulersketch) IS
    'The total number of values counted.';

CREATE FUNCTION euler_sketch_accuracy(eulersketch) RETURNS double precision
    AS 'MODULE_PATHNAME', 'euler_sketch_accuracy_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_accuracy(eulersketch) IS
    'The sketch''s relative accuracy, such as 0.0099997 at accuracy level 5.';

CREATE FUNCTION euler_sketch_accuracy_level(eulersketch) RETURNS integer
    AS 'MODULE_PATHNAME', 'euler_sketch_accuracy_level_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_accuracy_level(eulersketch) IS
    'The sketch''s accuracy level, 1 to 16, or NULL for a sketch that is not on the ladder. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_sketch_to_text(eulersketch) RETURNS text
    AS 'MODULE_PATHNAME', 'euler_sketch_to_text_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_to_text(eulersketch) IS
    'The sketch''s text form: Base64 on one line.';

CREATE FUNCTION euler_sketch_from_text(text) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'euler_sketch_from_text_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_from_text(text) IS
    'Reads a sketch from its text form.';

-- ---------------------------------------------------------------------------------------------
-- Bounds, sum and mean, subtraction and the two-sample tests. A result with several fields is a
-- row whose columns are the OUT parameters: read one with (euler_sketch_rank_bounds(s, v)).lower
-- or all of them with SELECT * FROM euler_sketch_rank_bounds(s, v). A bound is certain, not a
-- confidence interval: the true answer for the values the sketch was built from is always inside.
-- ---------------------------------------------------------------------------------------------

CREATE FUNCTION euler_sketch_rank_bounds(eulersketch, double precision,
    OUT lower double precision,
    OUT upper double precision)
    AS 'MODULE_PATHNAME', 'euler_sketch_rank_bounds_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_rank_bounds(eulersketch, double precision) IS
    'The certain range that holds the fraction of the sketch''s values at or below a value. NULL if the sketch is empty.';

CREATE FUNCTION euler_sketch_count_between_bounds(eulersketch, double precision, double precision,
    OUT lower bigint,
    OUT upper bigint)
    AS 'MODULE_PATHNAME', 'euler_sketch_count_between_bounds_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_count_between_bounds(eulersketch, double precision, double precision) IS
    'The certain range that holds the number of the sketch''s values above low and at or below high. A NULL threshold means no limit on that side.';

CREATE FUNCTION euler_sketch_quantile_with_bounds(eulersketch, double precision,
    OUT value double precision,
    OUT value_lower double precision,
    OUT value_upper double precision,
    OUT rank_lower double precision,
    OUT rank_upper double precision)
    AS 'MODULE_PATHNAME', 'euler_sketch_quantile_with_bounds_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_quantile_with_bounds(eulersketch, double precision) IS
    'The value at quantile q, a fraction from 0 to 1, with the certain bounds on that value and on its rank. NULL if the sketch is empty.';

CREATE FUNCTION euler_sketch_sum(eulersketch) RETURNS double precision
    AS 'MODULE_PATHNAME', 'euler_sketch_sum_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_sum(eulersketch) IS
    'The estimated sum of the sketch''s values: within the sketch''s accuracy, not exact. NULL if the sketch is empty.';

CREATE FUNCTION euler_sketch_mean(eulersketch) RETURNS double precision
    AS 'MODULE_PATHNAME', 'euler_sketch_mean_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_mean(eulersketch) IS
    'The estimated mean of the sketch''s values: within the sketch''s accuracy, not exact. NULL if the sketch is empty.';

CREATE FUNCTION euler_sketch_sum_with_bounds(eulersketch,
    OUT value double precision,
    OUT lower double precision,
    OUT upper double precision)
    AS 'MODULE_PATHNAME', 'euler_sketch_sum_with_bounds_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_sum_with_bounds(eulersketch) IS
    'The estimated sum of the sketch''s values with bounds that always contain the true sum. NULL if the sketch is empty.';

CREATE FUNCTION euler_sketch_mean_with_bounds(eulersketch,
    OUT value double precision,
    OUT lower double precision,
    OUT upper double precision)
    AS 'MODULE_PATHNAME', 'euler_sketch_mean_with_bounds_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_mean_with_bounds(eulersketch) IS
    'The estimated mean of the sketch''s values with bounds that always contain the true mean. NULL if the sketch is empty.';

CREATE FUNCTION euler_sketch_subtract(eulersketch, eulersketch) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'euler_sketch_subtract_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_subtract(eulersketch, eulersketch) IS
    'Removes sketch b''s counts from sketch a, the inverse of euler_sketch_merge. Fails if b was not part of a.';

CREATE FUNCTION euler_sketch_ab_mann_whitney(eulersketch, eulersketch,
    OUT probability double precision,
    OUT probability_lower double precision,
    OUT probability_upper double precision,
    OUT p_value double precision)
    AS 'MODULE_PATHNAME', 'euler_sketch_ab_mann_whitney_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_ab_mann_whitney(eulersketch, eulersketch) IS
    'The Mann-Whitney test of whether values of sketch a tend to be larger than values of sketch b: the probability that one is, its certain bounds, and a two-sided p-value. NULL if either sketch is empty.';

CREATE FUNCTION euler_sketch_ab_threshold_test(eulersketch, eulersketch, double precision,
    OUT share_a double precision,
    OUT share_b double precision,
    OUT p_value double precision)
    AS 'MODULE_PATHNAME', 'euler_sketch_ab_threshold_test_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;
COMMENT ON FUNCTION euler_sketch_ab_threshold_test(eulersketch, eulersketch, double precision) IS
    'Tests whether the share of values above a threshold differs between sketches a and b: each share and a two-sided p-value. NULL if either sketch is empty.';

-- ---------------------------------------------------------------------------------------------
-- euler_sketch_agg(value [, accuracy_level]): one aggregate per numeric type, so PostgreSQL never
-- casts a value on its way in. The accuracy level is a whole number from 1 to 16 and defaults to
-- 5, about 1%. It is NOT the scaling factor m: level L means m = 2^(L - 1).
-- ---------------------------------------------------------------------------------------------

CREATE FUNCTION euler_sketch_agg_combine(internal, internal) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_combine_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_serialize(internal) RETURNS bytea
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_serialize_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_deserialize(bytea, internal) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_deserialize_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_final(internal) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_final_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_float8(internal, double precision) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_float8_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_float8_level(internal, double precision, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_float8_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_sketch_agg(double precision) (
    SFUNC = euler_sketch_agg_float8,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(double precision) IS
    'Builds a sketch at accuracy level 5, about 1%. NULL over no countable values.';

CREATE AGGREGATE euler_sketch_agg(double precision, integer) (
    SFUNC = euler_sketch_agg_float8_level,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(double precision, integer) IS
    'Builds a sketch at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_sketch_agg_float4(internal, real) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_float4_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_float4_level(internal, real, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_float4_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_sketch_agg(real) (
    SFUNC = euler_sketch_agg_float4,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(real) IS
    'Builds a sketch at accuracy level 5, about 1%. NULL over no countable values.';

CREATE AGGREGATE euler_sketch_agg(real, integer) (
    SFUNC = euler_sketch_agg_float4_level,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(real, integer) IS
    'Builds a sketch at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_sketch_agg_int8(internal, bigint) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_int8_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_int8_level(internal, bigint, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_int8_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_sketch_agg(bigint) (
    SFUNC = euler_sketch_agg_int8,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(bigint) IS
    'Builds a sketch at accuracy level 5, about 1%. NULL over no countable values.';

CREATE AGGREGATE euler_sketch_agg(bigint, integer) (
    SFUNC = euler_sketch_agg_int8_level,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(bigint, integer) IS
    'Builds a sketch at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_sketch_agg_int4(internal, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_int4_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_int4_level(internal, integer, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_int4_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_sketch_agg(integer) (
    SFUNC = euler_sketch_agg_int4,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(integer) IS
    'Builds a sketch at accuracy level 5, about 1%. NULL over no countable values.';

CREATE AGGREGATE euler_sketch_agg(integer, integer) (
    SFUNC = euler_sketch_agg_int4_level,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(integer, integer) IS
    'Builds a sketch at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_sketch_agg_int2(internal, smallint) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_int2_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_int2_level(internal, smallint, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_int2_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_sketch_agg(smallint) (
    SFUNC = euler_sketch_agg_int2,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(smallint) IS
    'Builds a sketch at accuracy level 5, about 1%. NULL over no countable values.';

CREATE AGGREGATE euler_sketch_agg(smallint, integer) (
    SFUNC = euler_sketch_agg_int2_level,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(smallint, integer) IS
    'Builds a sketch at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_sketch_agg_numeric(internal, numeric) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_numeric_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_agg_numeric_level(internal, numeric, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_agg_numeric_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_sketch_agg(numeric) (
    SFUNC = euler_sketch_agg_numeric,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(numeric) IS
    'Builds a sketch at accuracy level 5, about 1%. NULL over no countable values.';

CREATE AGGREGATE euler_sketch_agg(numeric, integer) (
    SFUNC = euler_sketch_agg_numeric_level,
    STYPE = internal,
    FINALFUNC = euler_sketch_agg_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_agg(numeric, integer) IS
    'Builds a sketch at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

-- ---------------------------------------------------------------------------------------------
-- euler_sketch_merge_agg(sketch)
-- ---------------------------------------------------------------------------------------------

CREATE FUNCTION euler_sketch_merge_agg_step(internal, eulersketch) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_merge_agg_step_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_merge_agg_combine(internal, internal) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_merge_agg_combine_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_sketch_merge_agg_serialize(internal) RETURNS bytea
    AS 'MODULE_PATHNAME', 'euler_sketch_merge_agg_serialize_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE FUNCTION euler_sketch_merge_agg_deserialize(bytea, internal) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_sketch_merge_agg_deserialize_wrapper'
    LANGUAGE C IMMUTABLE STRICT PARALLEL SAFE;

CREATE FUNCTION euler_sketch_merge_agg_final(internal) RETURNS eulersketch
    AS 'MODULE_PATHNAME', 'euler_sketch_merge_agg_final_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_sketch_merge_agg(eulersketch) (
    SFUNC = euler_sketch_merge_agg_step,
    STYPE = internal,
    FINALFUNC = euler_sketch_merge_agg_final,
    COMBINEFUNC = euler_sketch_merge_agg_combine,
    SERIALFUNC = euler_sketch_merge_agg_serialize,
    DESERIALFUNC = euler_sketch_merge_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_sketch_merge_agg(eulersketch) IS
    'Merges stored sketches, skipping NULLs. NULL over no sketches. Fails if any two scaling factors do not divide one another.';

-- ---------------------------------------------------------------------------------------------
-- euler_approx_percentile(value, q [, accuracy_level]) and
-- euler_approx_percentiles(value, array of q [, accuracy_level]): a percentile in one call, equal
-- to euler_sketch_quantile or euler_sketch_quantiles over euler_sketch_agg. q is a fraction from
-- 0 to 1, not a percentage, and must be a constant, as must the accuracy level. One aggregate per
-- numeric type, as for euler_sketch_agg, whose partial states these share.
-- ---------------------------------------------------------------------------------------------

CREATE FUNCTION euler_approx_percentile_final(internal) RETURNS double precision
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_final_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_approx_percentiles_final(internal) RETURNS double precision[]
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_final_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE FUNCTION euler_approx_percentile_float8(internal, double precision, double precision) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_float8_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(double precision, double precision) (
    SFUNC = euler_approx_percentile_float8,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(double precision, double precision) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentile_float8_level(internal, double precision, double precision, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_float8_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(double precision, double precision, integer) (
    SFUNC = euler_approx_percentile_float8_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(double precision, double precision, integer) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentiles_float8(internal, double precision, double precision[]) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_float8_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(double precision, double precision[]) (
    SFUNC = euler_approx_percentiles_float8,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(double precision, double precision[]) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentiles_float8_level(internal, double precision, double precision[], integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_float8_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(double precision, double precision[], integer) (
    SFUNC = euler_approx_percentiles_float8_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(double precision, double precision[], integer) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentile_float4(internal, real, double precision) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_float4_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(real, double precision) (
    SFUNC = euler_approx_percentile_float4,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(real, double precision) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentile_float4_level(internal, real, double precision, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_float4_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(real, double precision, integer) (
    SFUNC = euler_approx_percentile_float4_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(real, double precision, integer) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentiles_float4(internal, real, double precision[]) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_float4_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(real, double precision[]) (
    SFUNC = euler_approx_percentiles_float4,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(real, double precision[]) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentiles_float4_level(internal, real, double precision[], integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_float4_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(real, double precision[], integer) (
    SFUNC = euler_approx_percentiles_float4_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(real, double precision[], integer) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentile_int8(internal, bigint, double precision) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_int8_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(bigint, double precision) (
    SFUNC = euler_approx_percentile_int8,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(bigint, double precision) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentile_int8_level(internal, bigint, double precision, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_int8_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(bigint, double precision, integer) (
    SFUNC = euler_approx_percentile_int8_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(bigint, double precision, integer) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentiles_int8(internal, bigint, double precision[]) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_int8_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(bigint, double precision[]) (
    SFUNC = euler_approx_percentiles_int8,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(bigint, double precision[]) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentiles_int8_level(internal, bigint, double precision[], integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_int8_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(bigint, double precision[], integer) (
    SFUNC = euler_approx_percentiles_int8_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(bigint, double precision[], integer) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentile_int4(internal, integer, double precision) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_int4_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(integer, double precision) (
    SFUNC = euler_approx_percentile_int4,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(integer, double precision) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentile_int4_level(internal, integer, double precision, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_int4_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(integer, double precision, integer) (
    SFUNC = euler_approx_percentile_int4_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(integer, double precision, integer) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentiles_int4(internal, integer, double precision[]) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_int4_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(integer, double precision[]) (
    SFUNC = euler_approx_percentiles_int4,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(integer, double precision[]) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentiles_int4_level(internal, integer, double precision[], integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_int4_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(integer, double precision[], integer) (
    SFUNC = euler_approx_percentiles_int4_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(integer, double precision[], integer) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentile_int2(internal, smallint, double precision) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_int2_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(smallint, double precision) (
    SFUNC = euler_approx_percentile_int2,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(smallint, double precision) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentile_int2_level(internal, smallint, double precision, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_int2_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(smallint, double precision, integer) (
    SFUNC = euler_approx_percentile_int2_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(smallint, double precision, integer) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentiles_int2(internal, smallint, double precision[]) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_int2_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(smallint, double precision[]) (
    SFUNC = euler_approx_percentiles_int2,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(smallint, double precision[]) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentiles_int2_level(internal, smallint, double precision[], integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_int2_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(smallint, double precision[], integer) (
    SFUNC = euler_approx_percentiles_int2_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(smallint, double precision[], integer) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentile_numeric(internal, numeric, double precision) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_numeric_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(numeric, double precision) (
    SFUNC = euler_approx_percentile_numeric,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(numeric, double precision) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentile_numeric_level(internal, numeric, double precision, integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentile_numeric_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentile(numeric, double precision, integer) (
    SFUNC = euler_approx_percentile_numeric_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentile_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentile(numeric, double precision, integer) IS
    'The value at quantile q, a constant fraction from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';

CREATE FUNCTION euler_approx_percentiles_numeric(internal, numeric, double precision[]) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_numeric_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(numeric, double precision[]) (
    SFUNC = euler_approx_percentiles_numeric,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(numeric, double precision[]) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, within about 1%: accuracy level 5. NULL over no countable values.';

CREATE FUNCTION euler_approx_percentiles_numeric_level(internal, numeric, double precision[], integer) RETURNS internal
    AS 'MODULE_PATHNAME', 'euler_approx_percentiles_numeric_level_wrapper'
    LANGUAGE C IMMUTABLE PARALLEL SAFE;

CREATE AGGREGATE euler_approx_percentiles(numeric, double precision[], integer) (
    SFUNC = euler_approx_percentiles_numeric_level,
    STYPE = internal,
    FINALFUNC = euler_approx_percentiles_final,
    COMBINEFUNC = euler_sketch_agg_combine,
    SERIALFUNC = euler_sketch_agg_serialize,
    DESERIALFUNC = euler_sketch_agg_deserialize,
    PARALLEL = SAFE
);
COMMENT ON AGGREGATE euler_approx_percentiles(numeric, double precision[], integer) IS
    'The values at each quantile of a constant array of fractions from 0 to 1, of a column, at a constant accuracy level from 1 to 16. A level is not a scaling factor: level L means m = 2^(L - 1).';
