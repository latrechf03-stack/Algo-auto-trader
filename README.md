# ALGO Auto Trader — Binance Spot USDT

Android application source. The scanner requires a user-supplied CSV allowlist and trades only active Binance Spot USDT symbols present in that file. Symbols are validated against `exchangeInfo` (`status=TRADING`, `isSpotTradingAllowed=true`). Supported timeframes: 1H, 2H, and 4H.

## Strategy settings preserved

- Active signal cases: 3, 4, and 5 only.
- Timeframes: 1H, 2H, and 4H (user-selected).\n- Symbol universe: CSV allowlist only; no automatic fallback to all exchange symbols.
- Ratio filter: 0%–80%.
- Previous candle red and current candle green.
- Stoch RSI: RSI 14, Stochastic 14, K/D smoothing 3/3.
- Position allocation: 10% of total account capital, capped by free Spot USDT.
- Maximum reserved/open positions: 10.
- Target: +1.20R; stop trigger: -1.30R; stop-limit gap default: 0.20%.
- R is calculated from the signal candle close minus its low.

## Live trading

`LiveTradingBridge.kt` connects the signal scanner to `BinanceExecutionEngine.kt`. API credentials remain in the Android native layer and are encrypted using Android Keystore AES-GCM. The WebView never receives the API secret.

Live trading remains OFF by default. The user must explicitly enter `I_ACCEPT_REAL_SPOT_ORDERS` in the app to enable it. Once enabled, each confirmed symbol signal submits a MARKET BUY, then submits an OCO SELL list only after verifying the actual fill quantity and fees. The engine disables automatic retries for POST requests, persists client order IDs and uncertain states, and does not automatically market-sell if OCO protection fails.

The engine reconciles completed OCO lists before reserving another position slot. A completed OCO is only marked closed if Binance confirms that one of its legs was FILLED. An OCO list that is done without a verified fill remains reserved for manual review.

## Android background operation

The START button launches `MonitoringForegroundService`, which displays a persistent notification and holds a partial wake lock while the user-initiated scan is active. This is intended to keep monitoring active with the screen off. Android vendor battery controls can still interfere; set the app battery mode to Unrestricted. Force Stop, process termination, or closing/destroying the activity can stop the WebView scanner; this implementation does not claim autonomous scanning after force-stop or reboot.

## Important operating notes

- Use a dedicated Binance API key with Spot trading and read permissions only. Do not enable withdrawals or transfers.
- Keep the phone connected to a reliable network and power source.
- A `PROTECTED` result means the exchange returned an accepted OCO list. `BUY_UNKNOWN`, `OCO_UNKNOWN`, `BOUGHT_UNPROTECTED`, and `MANUAL_REVIEW` require immediate manual inspection in Binance. Never retry those orders blindly.
- STOP stops new scanning/signals; it does not cancel existing OCO protection orders.
- The app cannot guarantee fills at the displayed prices, prevent market gaps, or guarantee that a stop-limit order will execute.

## Build

Open the repository in Android Studio and build the `app` module. The source package does not include a Gradle wrapper. Use a compatible Android Gradle Plugin/Kotlin setup with JDK 17 and Android SDK 35.

## Verification status

JavaScript syntax was checked with Node.js. This environment did not have Gradle, Android SDK, or Android build tooling, so Kotlin compilation, APK generation, unit tests, and Binance live integration were not verified here. Do not treat this source package as production-certified; review and test it with a Binance Spot test environment or a restricted small-value account before enabling real orders.


## App branding
The supplied ALGO AUTO TRADER artwork is bundled in `app/src/main/assets/algo-auto-trader-brand-logo.png`. The launcher icon and in-app header mark use the matching bull/AI crop.
