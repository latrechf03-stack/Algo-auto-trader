حزمة كود تمهيدية لنقل الماسح إلى Foreground Service
====================================================

هذه الحزمة ليست APK ولا تعديلاً مكتملاً جاهزاً للتداول. تحتوي على:
- BackgroundWebViewHost.kt: مالك WebView مستقل عن Activity، يعمل على Main thread.
- MonitoringForegroundService.integration.kt.txt: مواضع الربط المطلوبة في الخدمة الحالية.
- index.html.patch.txt: حفظ قائمة CSV واستعادتها وتشغيل الماسح داخل WebView الخدمة.

لماذا لا يكفي استبدال ملف الخدمة فقط؟
------------------------------------
النسخة الحالية تحتوي على MainActivity.Bridge كـ inner class. هذا الجسر يستعمل
Activity لتحديث الواجهة وقراءة الأرصدة. كذلك LiveTradingBridge و
BinanceReconciliationBridge مرتبطان بـ WebView. لذلك يجب نقل إنشاء هذه الجسور
ومصدر مفاتيح API وقراءة الرصيد إلى طبقة لا تعتمد على Activity.

الترتيب الإلزامي للدمج
----------------------
1) أضف BackgroundWebViewHost.kt إلى app/src/main/java/com/algo/autotrader/.
2) طبّق تغييرات الخدمة الواردة في ملف integration، بعد نقل جسور Android إلى
   service/application scope. لا تترك أماكن REQUIRED فارغة في النسخة النهائية.
3) طبّق index.html.patch.txt بعناية، مع الحفاظ على منطق detectLiveSignals
   وfirstPass وfinalPass كما هو دون تغيير.
4) اجعل START/STOP في MainActivity يرسلان ACTION_START/ACTION_STOP فقط؛ لا تبدأ
   schedulerTick داخل WebView الواجهة.
5) يجب أن يملك WebView الخدمة AlgoNativeBridge مستقلاً يوفر على الأقل:
   - updateBackgroundMonitoringStats
   - refreshUsdtBalance مع callback إلى window.updateCapitalAllocation(...)
   - refreshOpenOcoCount
   ويجب توفير saveApiKeys/testBinanceConnection من واجهة التطبيق فقط أو من
   مستودع مشترك، وليس من WebView الخدمة.
6) أنشئ BinanceExecutionEngine وLiveTradingBridge وReconciliationBridge مرة
   واحدة ضمن الخدمة، واجعل callbacks ترجع إلى scannerHost.evaluate(...).
7) أضف اختبارات تمنع إرسال BUY عند استعادة الخدمة قبل اكتمال التهيئة، وتمنع
   تكرار signalId عند إعادة التشغيل. لا تكرر POST عند نتيجة BUY مجهولة.
8) لا تحذف أو تغيّر تشفير Android Keystore أو قراءة المحافظ الثلاث. انقلها إلى
   SecureCredentialsStore/BalanceRepository مع اختبارات مطابقة قبل ربطها بالخدمة.

تنبيه بالغ الأهمية
------------------
الملف الحالي يوضح الهيكل الصحيح لكنه لا يكفي وحده لتشغيل التداول في الخلفية؛
لا توجد هنا نسخة جاهزة من AlgoNativeBridge المستخرج من MainActivity. لا تفعّل
التداول الحقيقي اعتماداً على هذه الحزمة قبل إكمال الجسور وبناء APK واختباره.

Android قد يوقف الخدمة عند Force Stop أو قيود الشركة المصنّعة أو إعادة تشغيل
الهاتف. Foreground Service تحسن الاستمرارية ولا تضمن بقاء العملية للأبد.
