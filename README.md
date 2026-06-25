# AudibleHR
Android app which starts beeping when your heart rate exceeds a minimum threhold, with frequency of beeps increasing as you approach a maximum threshold.  Like a parking sensor for your heart rate.

[![Support me on Ko-fi](https://img.shields.io/badge/Support%20Me%20on%20Ko--fi-F16061?style=for-the-badge&logo=ko-fi&logoColor=white)](https://ko-fi.com/nilogax)

## Overview

Many people have to monitor their heart rate carefully when exercising.  While you can set HR alerts on a Garmin device or in other HR apps they tend to only alert you when you cross a threshold.  I wanted something that would allow me to be aware that my HR was approaching my limit and do something about controlling it before it got too high, hence this project.

![screenshot](./images/screenshot.png)

If you've found AudibleHR useful a coffee is always appreciated!

[![ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/nilogax)

## Building the Android App

The easiest way to get this is to install the APK from the [latest release](https://github.com/Nilogax/AudibleHR/releases) onto your phone (the APK is in the `Assets` section of each release).  To do this you will need to enable the option to load APKs that aren't from Google Play - check the details of this for your phone.

Alternatively you can build it from the source code using Android Studio:

1. Download and install Android Studio from https://developer.android.com/studio  This may take some time.

1. In Android Studio use `File/Open` to a select the `/AudibleHR Android` folder in your cloned repository.  Android Studio will now scan the project folder and download all the resources needed.  This may take some time.  If Android Studio asks about updating/upgrading components then the safest option for an unfamiliar user is usually 'No'.

1. Enable Developer Options on your phone, this is usually done by navigating to `Settings/About phone` and tapping the `Build number` repeatedly.

1. Connect your phone to Android Studio.  This is usually done via WiFi - search for `Wireless debugging` in your phone's settings and enable this option, then choose `Pair device with pairing code`.  In Android Studio go to `Tools/Device Manager`, click the `Pair devices using WiFi` option, select `Pair using pairing code`.  After a short wait your phone should be listed on the screen as `Device at xyz.xyz.xyz.xyz`, click `Pair` then enter the code that's shown on your phone screen.

1. Build and install the AudibleHR app.  In Android Studio choose `Run/Run app`.  Android Studio will then build the AudibleHR app, install it on your phone and activate it.

## Usage

The app requires Bluetooth permission (`Find...nearby devices`) to connect to a heart rate sensor and Notification permission to allow a persistent notification for the background service.  These will be requested when first needed.

To use the app first activate your heart rate sensor then use the `Scan for HR sensor` button to find it and pair with it.  Once paired the sensor will be retained and will auto connect when you start the app before an activity.

Adjust the `Alert start` slider to the heart rate where you want the phone to start beeping, then adjust the `Max HR` slider to the upper end of your desired heart rate range.  Once your heart rate reaches `Max HR` the phone will emit a continuous tone.

The `Trend window` slider adjusts the time period that is used to determine your heart rate trend - if the trend shows an increasing heart rate the phone will use a high pitch tone, and if it is decreasing the phone will use a lower pitch tone.  A shorter window will react quicker than a longer window, but a longer window will give a more stable trend indication than a short window which may be 'jumpy' if your heart rate is fluctuating a small amount.

Toggle the `Test mode` switch to bring up a `Simulated HR` slider that will allow you to experiment with the settings without having a heart rate sensor paired.


## Release History

Distributed under the GPL-2.0 license. See ``LICENSE`` for more information.

* 0.9.0 (25/6/2026)
    * First Beta release


