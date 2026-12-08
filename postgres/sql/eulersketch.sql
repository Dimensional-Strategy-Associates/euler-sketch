-- EulerSketch for PostgreSQL: the eulersketch type and the ten euler_sketch_ functions of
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
-- Scalar functions. All are STRICT: a NULL argument gives NULL.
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
