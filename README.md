# IMU Data Generator

Android app for logging smartphone IMU (accelerometer, gyroscope, magnetometer) and GPS data to CSV files. 
Built for navigation research — specifically for collecting real-world vehicle datasets to study dead reckoning, sensor fusion, and GNSS-resilient navigation.

## Features

- Records accelerometer, gyroscope, and magnetometer at ~100Hz
- Records GPS at 1Hz via `LocationManager`
- Foreground service — continues recording with screen off
- Live GPS status indicator (disabled / waiting for fix / connected)
- Live sample counters updated every 500ms
- Exports session as `.zip` containing two CSVs via Android share sheet
- Sessions stored in app-specific external storage — no special permissions needed on API 31+

## Output Format

Each recording session produces two files inside a timestamped folder:

**`imu.csv`**
```
timestamp_ns, elapsed_ms, accel_x, accel_y, accel_z, gyro_x, gyro_y, gyro_z, mag_x, mag_y, mag_z
```
- `timestamp_ns` — hardware sensor timestamp in nanoseconds
- `elapsed_ms` — milliseconds since recording started
- Accelerometer in m/s², gyroscope in rad/s, magnetometer in µT

**`gps.csv`**
```
timestamp_ms, elapsed_ms, latitude, longitude, altitude, speed_ms, accuracy_m, provider
```
- `timestamp_ms` — Unix timestamp in milliseconds
- `speed_ms` — speed in m/s
- `accuracy_m` — horizontal accuracy in meters

## Requirements

- Android 12+ (API 35+)
- Permissions: `ACCESS_FINE_LOCATION`, `HIGH_SAMPLING_RATE_SENSORS`, `FOREGROUND_SERVICE_LOCATION`

## Installation
Download the APK from [Releases](https://github.com/drdpov/imu-gps-data-collector/releases).
Enable "Install from unknown sources" in Android settings before installing.

## Dev Setup

1. Clone the repo and open in Android Studio
2. Build and install on device
3. Grant location permission on first launch
4. Enable GPS on your device before recording

## Usage

1. Tap **Start Recording** — the foreground service starts immediately
2. Wait for GPS status to show **connected** (requires outdoor clear sky view)
3. Drive or walk your route
4. Tap **Stop Recording**
5. Tap **Share Last Session** to export the zip

## Privacy Note

GPS coordinates are recorded as-is. If you intend to publish collected data, apply a fixed lat/lon offset before sharing to anonymize the location while preserving trajectory integrity.

## Research Context

This app was built to collect smartphone IMU + GPS data for research on resilient vehicle navigation under persistent GNSS spoofing conditions. 
The collected data is used to evaluate dead reckoning accuracy and map-matching-based drift correction without network connectivity.

## License

MIT License

Copyright (c) 2026

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.