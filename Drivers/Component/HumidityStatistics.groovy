/**
 *  ============================================================================
 *  HUMIDITY STATISTICS DRIVER - ATTRIBUTE STORE FOR HUMIDITY ANALYSIS
 *  ============================================================================
 *
 *  PURPOSE:
 *  A virtual component device that only stores attributes. The Bathroom Fan
 *  Controller app calculates every statistic (time-weighted averages, rolling
 *  averages, rates of change, standard deviation, daily minimum/maximum) and
 *  publishes the results here with sendEvent(dni, ...). This driver has no
 *  commands, preferences or logic of its own.
 *
 *  MIT License
 *  Copyright 2023 Daniel Winks (daniel.winks@gmail.com)
 *
 *  Permission is hereby granted, free of charge, to any person obtaining a copy
 *  of this software and associated documentation files (the "Software"), to deal
 *  in the Software without restriction, including without limitation the rights
 *  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 *  copies of the Software, and to permit persons to whom the Software is
 *  furnished to do so, subject to the following conditions:
 *
 *  The above copyright notice and this permission notice shall be included in all
 *  copies or substantial portions of the Software.
 *
 *  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 *  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 *  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 *  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 *  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 *  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 *  SOFTWARE.
 **/

// Attribute-only component driver: the parent app calculates and publishes every value.
metadata {
  // Define the driver's basic information and capabilities
  definition(name: 'Humidity Statistics', namespace: 'dwinks', author: 'Daniel Winks', component: true) {
    // Declare this is a sensor device (reports data, doesn't control anything)
    capability 'Sensor'

    // ATTRIBUTES - Data points this device reports
    // These are the "readings" other apps can monitor and use

    // Primary Statistics (Most commonly used by apps)
    attribute 'timeWeightedAverage', 'NUMBER'        // Overall time-weighted average humidity
    attribute 'slowRollingAverage', 'NUMBER'         // Slow-moving average (stable baseline)
    attribute 'fastRollingAverage', 'NUMBER'         // Fast-moving average (responsive to changes)

    // Time Tracking (Internal data for calculations)
    attribute 'totalElapsedTime', 'NUMBER'           // Total milliseconds since first reading
    attribute 'elapsedTimeSinceLastUpdate', 'NUMBER' // Milliseconds since previous reading
    attribute 'totalTimeWeightedHumidity', 'NUMBER'  // Accumulated (time × humidity) for average calculation

    // Unix Timestamps (milliseconds since January 1, 1970)
    attribute 'unixTimeFirst', 'NUMBER'              // When first humidity reading was received
    attribute 'unixTimePrevious', 'NUMBER'           // When previous reading was received
    attribute 'unixTimeCurrent', 'NUMBER'            // When current reading was received

    // Humidity Values (The actual humidity percentages)
    attribute 'humidityPrevious', 'NUMBER'           // Previous humidity reading
    attribute 'humidityCurrent', 'NUMBER'            // Current humidity reading

    // Periodic Averages (Reset on schedule)
    attribute 'dailyTimeWeightedAverage', 'NUMBER'               // Today's time-weighted average
    attribute 'weeklyTimeWeightedAverage', 'NUMBER'              // This week's time-weighted average
    attribute 'dailyTimeWeightedAverageStartTime', 'NUMBER'      // Midnight timestamp when daily tracking started
    attribute 'weeklyTimeWeightedAverageStartTime', 'NUMBER'     // Sunday midnight when weekly tracking started

    // Trend Detection
    attribute 'isIncreasing', 'ENUM', ['true', 'false']          // Is humidity rising or falling?

    // Rate of Change
    attribute 'rateOfChange', 'NUMBER'                           // Humidity change rate (%/min)
    attribute 'shortTermRateOfChange', 'NUMBER'                  // Time-weighted local derivative (%/min)
    attribute 'measurementGap', 'ENUM', ['true', 'false']        // Previous interval exceeded the control gap
    attribute 'measurementGapMinutes', 'NUMBER'                  // Length of the previous reporting interval

    // Baseline Freeze (prevents rolling averages from updating during fan runs)
    attribute 'baselineFrozen', 'ENUM', ['true', 'false']

    // Fan Run Tracking (published by the parent app)
    attribute 'lastFanRunDurationMinutes', 'NUMBER'
    attribute 'lastFanHumidityDrop', 'NUMBER'
    attribute 'lastFanStartHumidity', 'NUMBER'
    attribute 'lastFanEndHumidity', 'NUMBER'

    // Advanced Statistics
    attribute 'smoothedRateOfChange', 'NUMBER'          // EMA-filtered rate of change (%/min)
    attribute 'humidityStdDev', 'NUMBER'                // Running standard deviation of humidity
    attribute 'emaVariance', 'NUMBER'                   // EMA-tracked variance (internal, used for stddev)
    attribute 'dailyMinHumidity', 'NUMBER'              // Today's minimum humidity reading
    attribute 'dailyMaxHumidity', 'NUMBER'              // Today's maximum humidity reading
    attribute 'rateOfChangeAcceleration', 'NUMBER'      // Second derivative — is rise speeding up? (%/min²)
    attribute 'currentSpikePeak', 'NUMBER'              // Peak humidity during current fan run
    attribute 'dailyMinutesAboveThreshold', 'NUMBER'    // Minutes today above configured threshold
    attribute 'householdHumidity', 'NUMBER'             // Last received household sensor reading
    attribute 'bathroomDifferential', 'NUMBER'          // Bathroom humidity minus household humidity
  }
}
