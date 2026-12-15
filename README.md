# ALGO Auto Trader — Android starter
واجهة Android أولية: CSV للقائمة المرفوعة فقط، فريم 4H، ماسح إشارات، سجل، START/STOP، حقول Binance API، تخزين AES-GCM عبر Android Keystore، اختبار اتصال حساب Spot، وهامش OCO قابل للتعديل افتراضياً 0.20%.

## تنبيه أساسي
هذا المشروع لا ينفذ أوامر شراء Market ولا ينشئ OCO فعلياً. اختبار API يختبر صلاحية الوصول للحساب فقط، وحقل الهامش محفوظ كإعداد واجهة. يجب إكمال منطق التنفيذ والحماية والتحقق من قواعد الحالات قبل أي تداول حقيقي. لا تمنح المفتاح صلاحية Withdraw.

## GitHub
ارفع محتويات هذا المجلد إلى مستودع GitHub. GitHub Actions يبني Debug APK عند push أو يدوياً، ثم يرفعه كـ Artifact. لا ترفع مفاتيح API إلى GitHub.
لا يتضمن المصدر Gradle Wrapper؛ يستخدم workflow Gradle على runner.
