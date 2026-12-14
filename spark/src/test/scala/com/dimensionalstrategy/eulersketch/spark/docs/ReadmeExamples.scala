package com.dimensionalstrategy.eulersketch.spark.docs

import org.apache.spark.sql.{DataFrame, SparkSession}

/**
 * The Scala examples of spark/README.md. The page shows the lines between each pair of markers,
 * and docs/check_examples.py fails if the two copies differ. ReadmeExamplesTest, a Java test,
 * runs them. This is the plugin's only Scala test source.
 */
object ReadmeExamples {

  /** Adds the functions to a session without the extension setting. */
  def register(spark: SparkSession): Unit = {
    // docs:begin register
    import com.dimensionalstrategy.eulersketch.spark.EulerSketchFunctions
    EulerSketchFunctions.register(spark)
    // docs:end register
  }

  /** The DataFrame API: the daily sketches, one fine sketch and the 99th percentile of each day. */
  def dataFrameApi(requests: DataFrame): Array[DataFrame] = {
    // docs:begin dataframe-api
    import com.dimensionalstrategy.eulersketch.spark.functions._
    import org.apache.spark.sql.functions.col

    val daily = requests.groupBy("day").agg(euler_sketch_agg(col("latency_ms")).as("sketch"))
    val fine = requests.agg(euler_sketch_agg(col("latency_ms"), 8).as("sketch")) // accuracy level 8
    val p99 = daily.select(euler_sketch_quantile(col("sketch"), 0.99))
    // docs:end dataframe-api
    Array(daily, fine, p99)
  }
}
