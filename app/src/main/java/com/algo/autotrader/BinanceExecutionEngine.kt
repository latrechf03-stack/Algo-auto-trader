25s
Run gradle testDebugUnitTest
Starting a Gradle Daemon (subsequent builds will be faster)
> Task :app:checkKotlinGradlePluginConfigurationErrors SKIPPED
> Task :app:preBuild UP-TO-DATE
> Task :app:preDebugBuild UP-TO-DATE
> Task :app:generateDebugResValues
> Task :app:checkDebugAarMetadata
> Task :app:mapDebugSourceSetPaths
> Task :app:generateDebugResources
> Task :app:packageDebugResources
> Task :app:mergeDebugResources
> Task :app:createDebugCompatibleScreenManifests
> Task :app:extractDeepLinksDebug
> Task :app:parseDebugLocalResources
> Task :app:processDebugMainManifest
> Task :app:processDebugManifest
> Task :app:preDebugUnitTestBuild UP-TO-DATE
> Task :app:javaPreCompileDebug
> Task :app:javaPreCompileDebugUnitTest
> Task :app:mergeDebugShaders
> Task :app:compileDebugShaders NO-SOURCE
> Task :app:processDebugManifestForPackage
> Task :app:generateDebugAssets UP-TO-DATE
> Task :app:mergeDebugAssets
> Task :app:processDebugResources
> Task :app:packageDebugUnitTestForUnitTest
> Task :app:generateDebugUnitTestConfig

> Task :app:compileDebugKotlin
w: file:///home/runner/work/Algo-auto-trader/Algo-auto-trader/app/src/main/java/com/algo/autotrader/MainActivity.kt:59:13 'var allowFileAccessFromFileURLs: Boolean' is deprecated. Deprecated in Java.
w: file:///home/runner/work/Algo-auto-trader/Algo-auto-trader/app/src/main/java/com/algo/autotrader/MainActivity.kt:60:13 'var allowUniversalAccessFromFileURLs: Boolean' is deprecated. Deprecated in Java.

> Task :app:compileDebugJavaWithJavac NO-SOURCE
> Task :app:bundleDebugClassesToRuntimeJar
> Task :app:bundleDebugClassesToCompileJar
> Task :app:processDebugJavaRes
> Task :app:compileDebugUnitTestKotlin
> Task :app:compileDebugUnitTestJavaWithJavac NO-SOURCE
> Task :app:processDebugUnitTestJavaRes

> Task :app:testDebugUnitTest

BinanceExecutionReconcilerTest > malformedLocalRecord_isReportedAsCorrupt_withoutNetworkRequest FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > unknownLocalState_isReportedForManualReview_withoutNetworkRequest FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > binanceNotFound_isReportedWithoutRetryOrLocalMutation FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > foundBuyAndActiveOco_areClassified_readOnly_andLocalRecordsStayUnchanged FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > finishedAndRejectedOcoStatuses_areReturnedForManualReview_withoutLocalMutation FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > missingClientId_isManualReview_andDoesNotCallServer FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > malformedBinanceResponse_isQueryFailed_andLocalRecordStaysUnchanged FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > serverFailure_isQueryFailed_andDoesNotChangeLocalRecord FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

BinanceExecutionReconcilerTest > missingOcoClientId_isManualReview_andDoesNotCallServer FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

ExecutionSafetyPolicyTest > malformedJson_isNotParsedAsFreshState FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

ExecutionSafetyPolicyTest > unknownState_isManualReviewAndReservesCapacity FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

ExecutionSafetyPolicyTest > activeAndUnresolvedStates_reserveCapacity FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

ExecutionSafetyPolicyTest > validState_isParsed FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

ExecutionSafetyPolicyTest > onlyExplicitTerminalStates_releaseReservedCapacity FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

ExecutionSafetyPolicyTest > nonStringPreferenceValue_isReservedFailClosed FAILED
    java.lang.AssertionError at MavenArtifactFetcher.java:129
        Caused by: java.util.concurrent.ExecutionException at AbstractFuture.java:596
            Caused by: java.io.IOException at HttpURLConnection.java:2059

15 tests completed, 15 failed


> Task :app:testDebugUnitTest FAILED
FAILURE: Build failed with an exception.
gradle/actions: Writing build results to /home/runner/work/_temp/.gradle-actions/build-results/__run-1797419999339.json

26 actionable tasks: 26 executed
* What went wrong:
Execution failed for task ':app:testDebugUnitTest'.
> There were failing tests. See the report at: file:///home/runner/work/Algo-auto-trader/Algo-auto-trader/app/build/reports/tests/testDebugUnitTest/index.html

* Try:
> Run with --scan to get full insights.

BUILD FAILED in 24s
Error: Process completed with exit
