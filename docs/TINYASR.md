<div dir="rtl">

# راهنمای معماری و استفاده از موتور صوت به متن آفلاین TinyASR در PixelBoard

این فورک از **PixelBoard** موتور سبک و آفلاین تبدیل صوت به متن [`dkaraush/tinyasr`](https://github.com/dkaraush/tinyasr) (دارای مجوز Apache-2.0) را همراه با تشخیص خودکار زبان گفتاری (`TinyLID`)، سیستم دانلود قابل‌ادامه و اعتبارسنجی رمزنگاری‌شده مستقیماً به کیبورد Gboard پچ‌شده اضافه می‌کند.

## ویژگی‌های کلیدی

1. **دو پروفایل بیلد (`Full` و `Slim`) + پشتیبانی دوگانه `arm64-v8a` و `armeabi-v7a`**:
   - **نسخه `Full`**: شامل کتابخانه بومی `libtinyasr_jni.so` (با تراز صفحه‌ای ۱۶ کیلوبایتی روی `arm64-v8a` و کرنل ARMv7 NEON روی `armeabi-v7a`)، `silero_vad.onnx.gz`، `tinypar.tpar.gz` و مدل فارسی v2 آماده (`fa.tzf.gz` با پشتیبانی از نیم‌فاصله، فارسی محاوره‌ای و کلمات انگلیسی داخل گفتار). در صورت حذف `fa.tzf`، گزینه «بازیابی آفلاین مدل فارسی» بدون نیاز به اینترنت در تنظیمات ظاهر می‌شود.
   - **نسخه `Slim`**: حدود ۳۴ مگابایت سبک‌تر؛ فقط شامل `libtinyasr_jni.so`، `silero_vad.onnx.gz` و `tinypar.tpar.gz` است و کاربر هر زبان دلخواه را از میان ۷۵ زبان درون برنامه دانلود یا ایمپورت می‌کند.
   - بسته‌های پچ `.mpp` یونیورسال هستند و هنگام پچ، به‌صورت خودکار فقط کتابخانه بومی متناظر با ABI فایل Gboard ورودی (`arm64-v8a` یا `armeabi-v7a`) را تزریق می‌کنند.
2. **شروع با تأخیر صفر و مدیریت هوشمند رم/پردازنده**:
   - بررسی لمس دکمه میکروفون (`onKeyboardViewTouch`) کاملاً بدون دیسک-I/O و از روی کش حافظه‌ای انجام می‌شود.
   - ضبط صوت (`AudioRecord`) بلافاصله **به‌صورت موازی** با بارگذاری مدل شروع می‌شود تا در Cold Start حتی نیم‌ثانیه اول گفتار از دست نرود.
   - مدل‌های بومی تا ۳ دقیقه در دستگاه‌های ۶۴ بیتی (`arm64-v8a`) و ۹۰ ثانیه در دستگاه‌های ۳۲ بیتی (`armeabi-v7a`) برای دیکته‌های پی‌درپی در رم نگه داشته می‌شوند و هنگام فشار حافظه سیستم (`ComponentCallbacks2.onTrimMemory`) بلافاصله آزاد می‌گردند.
   - پین‌کردن هسته‌های پرقدرت در `tinyasr_jni.c` علاوه بر `cpu_capacity` از `cpuinfo_max_freq` به‌عنوان جایگزین پشتیبانی می‌کند (سقف ۴ ترد روی ۶۴ بیتی و ۲ ترد روی ۳۲ بیتی).
3. **دقت بالا، سکوت هوشمند، `Context Biasing` و `TinyLID`**:
   - پیش‌نمایش زنده بدون تکرار با diff پیشوند مشترک (`TinyAsrEditorSession`) + پاس دوم دقیق (`beam=4`) + پاراگراف‌بندی خودکار (`tinypar`).
   - تشخیص سکوت هوشمند ترکیبی از **Silero VAD + رویداد عصبی EOU + کف نویز تطبیقی** (به‌جای آستانه ثابت صوتی).
   - ارسال خودکار ~۳۰۰ کاراکتر قبل از کرسر (کاملاً آفلاین و موقت در رم) و **واژه‌نامه اختصاصی کاربر** به `tinyasr_session_set_context` برای تشخیص دقیق‌تر اسامی خاص و اصطلاحات.
   - مدیریت قابل تنظیم صدای پس‌زمینه (**AudioFocus**: کاهش صدا پیش‌فرض / مکث کامل / خاموش) و حذف نویز سخت‌افزاری میکروفون (**NoiseSuppressor**).
   - **تشخیص خودکار زبان گفتار (`TinyLID` — اختیاری، ~۳.۷ مگابایت)**: با دانلود `tinylid.bin` در تنظیمات و انتخاب حالت «خودکار از روی صدا»، زبان گفتار از میان مدل‌های نصب‌شده تشخیص داده شده و کل بافر صوتی ابتدای صحبت بدون افت کلمه به مدل صحیح تحویل داده می‌شود.
4. **دانلودر مقاوم، قابل‌ادامه و امن (۷۵ زبان)**:
   - مدیر دانلود پایدار (`TinyAsrDownloadManager`) مستقل از چرخه حیات صفحه تنظیمات (ادامه دانلود پس از بستن صفحه، توقف موقت / ادامه / لغو و جستجو در میان ۷۵ زبان).
   - پشتیبانی کامل از **`HTTP Range` (`206 Partial Content`)** با فایل `.part` برای ادامه دانلود پس از قطعی شبکه یا VPN.
   - راستی‌آزمایی رمزنگاری‌شده هر ۴۱ فایل کاتالوگ (پین‌شده روی کامیت `c2e03f2644`) با بررسی دوگانه **`SHA-256`** (HuggingFace) و **`Git Blob SHA-1`** (GitHub) و حذف خودکار فایل خراب یا دست‌کاری‌شده.
   - الزام `HTTPS` برای میرورهای عمومی و اجازه `http://` صرفاً برای آدرس‌های شبکه محلی (`localhost` / LAN).
   - نمایش تفکیک فضای ذخیره‌سازی و پاک‌سازی یک‌کلیکی فایل‌های موقت و نیمه‌کاره.

## معماری فنی

</div>

<div dir="ltr">

```text
tinyasr-jni/
├── vendor/tinyasr/              # Zero-dependency Rust source (dkaraush/tinyasr)
├── jni/tinyasr_jni.c            # TinyASR + TinyLID JNI bridge, big/perf core affinity, zero-alloc empty push
├── build-android.ps1            # Windows build script for libtinyasr_jni.so
└── build-android.sh             # Linux/macOS/CI build script for libtinyasr_jni.so

tools/
├── fetch_tinyasr_models.py      # Build-time fetcher supporting --profile full | slim
└── sanitize_apk_resources.py    # Enforces ZIP_STORED on lib/**/*.so + zipalign -P 16

pixelboard-patches/
├── extensions/extension/.../tinyasr/
│   ├── TinyAsrNative.java          # Thread-safe JNI wrapper for tinyasr.h & tinylid.h
│   ├── TinyAsrModelCatalog.java    # Pinned 75-language catalog, 41 SHA-256/Git-SHA1 digests, LAN mirror guard
│   ├── TinyAsrSettings.java        # In-process preferences (engine, language/TinyLID, AudioFocus, vocab, mirror)
│   ├── TinyAsrEventParser.java     # JSON event parser (commit / partial / replace / eou)
│   ├── TinyAsrModelStorage.java    # Zero-IO cache, HTTP Range .part resume, SHA-256 verify, offline restore, cleanup
│   ├── TinyAsrDownloadManager.java # Singleton persistent background download manager with pause/resume/throttling
│   ├── TinyAsrEngine.java          # Parallel AudioRecord, TinyLID replay, adaptive EOU silence, AudioFocus, 3m cache
│   ├── TinyAsrEditorSession.java   # Verified common-prefix diffing (prevents duplicate partials across all editors)
│   ├── TinyAsrVoiceOverlay.java    # Material 3 floating voice bar (Dark/Light & RTL aware)
│   ├── TinyAsrRuntime.java         # Zero-IO touch hooks, ComponentCallbacks2 trimMemory, context biasing
│   └── TinyAsrSettingsFeature.java # Full TinyASR settings, catalog search, TinyLID, vocab & storage management
└── patches/.../features/tinyasr/
    ├── GboardTinyAsrBytecodePatch.kt # Version-agnostic LatinIME & SoftKeyboardView hooks
    └── GboardTinyAsrResourcePatch.kt # Injects libtinyasr_jni.so, Full/Slim model assets & permissions
```

</div>

<div dir="rtl">

## راهنمای بیلد محلی

### ویندوز (PowerShell)

برای ساخت بسته پچ نسخه کامل (`Full` با مدل فارسی v2 پیش‌فرض):

</div>

<div dir="ltr">

```powershell
.\build.ps1 -Rebuild
```

</div>

<div dir="rtl">

برای ساخت بسته پچ نسخه سبک (`Slim` بدون مدل فارسی داخل APK):

</div>

<div dir="ltr">

```powershell
.\build.ps1 -Rebuild -Slim
```

</div>

<div dir="rtl">

برای تولید APK نهایی با ارائه فایل پایه Gboard `arm64-v8a` (`.apk` یا `.apkm`):

</div>

<div dir="ltr">

```powershell
.\build.ps1 -Rebuild -InputApk "input\gboard-18.8.4.apkm"
.\build.ps1 -Rebuild -Slim -InputApk "input\gboard-18.8.4.apkm"
```

</div>

<div dir="rtl">

### لینوکس / macOS

</div>

<div dir="ltr">

```bash
./build.sh --rebuild "/path/to/gboard-18.8.4.apkm"
./build.sh --rebuild --slim "/path/to/gboard-18.8.4.apkm"
```

</div>

<div dir="rtl">

## مجوزها و قدردانی

- کد پچ‌های PixelBoard تحت مجوز **GNU GPLv3** منتشر شده است.
- موتور و مدل‌های **tinyasr** و **tinylid** اثر [@dkaraush](https://github.com/dkaraush/tinyasr) تحت مجوز **Apache License 2.0** هستند.
- تشخیص فعالیت گفتار از **Silero VAD** (مجوز MIT) استفاده می‌کند.

</div>
