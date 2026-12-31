<div dir="rtl">

# راهنمای معماری و استفاده از موتور صوت به متن آفلاین TinyASR در PixelBoard

این فورک از **PixelBoard** موتور سبک و آفلاین تبدیل صوت به متن [`dkaraush/tinyasr`](https://github.com/dkaraush/tinyasr) (دارای مجوز Apache-2.0) را مستقیماً به کیبورد Gboard پچ‌شده اضافه می‌کند.

## ویژگی‌های کلیدی

1. **آماده برای استفاده کاملاً آفلاین (مدل فارسی v2 پیش‌فرض)**:
   - کتابخانه بومی `libtinyasr_jni.so` (`arm64-v8a` با تراز ۱۶ کیلوبایتی برای اندروید ۱۵ تا ۱۷) و فایل‌های فشرده `fa.tzf.gz` (مدل فارسی نسخه ۲ با پشتیبانی از نیم‌فاصله، فارسی محاوره‌ای و کلمات انگلیسی داخل گفتار)، `silero_vad.onnx.gz` (تشخیص فعالیت گفتار) و `tinypar.tpar.gz` (پاراگراف‌بندی خودکار متن‌های بالای ۳۰۰ کاراکتر) به‌صورت آماده در بیلد قرار می‌گیرند.
2. **هم‌زیستی هوشمند با Gboard / Gemini Rambler**:
   - در **تنظیمات پیشرفته ← Rambler & Voice ← تایپ صوتی آفلاین TinyASR** می‌توانید موتور دکمه میکروفون اصلی کیبورد را بین **TinyASR آفلاین** و **Gboard / Rambler** تغییر دهید و وارد تنظیمات کامل و مدیریت ۷۵ زبان شوید.
   - قابلیت **بازگشت هوشمند (Smart Fallback)** به‌طور پیش‌فرض فعال است: وقتی کیبورد روی زبان فارسی است، میکروفون مستقیم TinyASR آفلاین را اجرا می‌کند؛ و وقتی کیبورد روی زبان دیگری (مثلاً انگلیسی) است و مدل TinyASR آن دانلود نشده باشد، به‌صورت خودکار به Gboard/Rambler برمی‌گردد.
   - روی نوار صوتی شناور نیز دکمه تغییر سریع به **Gboard**، سوییچر زبان، **واگرد (Undo)**، **پایان** و **لغو** قرار دارد.
3. **دقت بالا + پیش‌نمایش زنده بدون تکرار**:
   - هنگام صحبت، پیش‌نمایش زنده از طریق الگوریتم diff پیشوند مشترک (`TinyAsrEditorSession`) نمایش داده می‌شود و پس از مکث یا پایان ضبط، پاس دوم دقیق (`beam=4`) به‌همراه نقطه‌گذاری و پاراگراف‌بندی (`tinypar`) متن نهایی را ثبت می‌کند.
   - توقف خودکار پس از سکوت ممتد (پیش‌فرض ۸ ثانیه؛ قابل تنظیم روی غیرفعال/دستی یا ۵، ۸، ۱۵، ۳۰ ثانیه).
4. **مدیریت ۷۵ زبان و ایمپورت محلی**:
   - دانلود درون‌برنامه‌ای تمام ۷۵ زبان `tinyasr` با اولویت GitHub و جایگزین خودکار HuggingFace (و امکان تعیین آدرس میرور دلخواه).
   - ایمپورت استریمی فایل‌های محلی `.tzf` یا `.tzf.gz` بدون نیاز به اینترنت و بدون اشغال حافظه رم بالا.

## معماری فنی

</div>

<div dir="ltr">

```text
tinyasr-jni/
├── vendor/tinyasr/              # Zero-dependency Rust source (dkaraush/tinyasr)
├── jni/tinyasr_jni.c            # JNI bridge with big-core pinning & monotonic clock
├── build-android.ps1            # Windows build script for libtinyasr_jni.so
└── build-android.sh             # Linux/macOS/CI build script for libtinyasr_jni.so

tools/
├── fetch_tinyasr_models.py      # Build-time fetcher & validator for bundled models
└── sanitize_apk_resources.py    # Enforces ZIP_STORED on lib/**/*.so + zipalign -P 16

pixelboard-patches/
├── extensions/extension/.../tinyasr/
│   ├── TinyAsrNative.java          # Safe JNI wrapper with unit-testable boundary
│   ├── TinyAsrModelCatalog.java    # 75-language catalog & BCP-47 tag normalization
│   ├── TinyAsrSettings.java        # In-process preferences (no restart required)
│   ├── TinyAsrEventParser.java     # JSON event parser (commit / partial / replace / eou)
│   ├── TinyAsrModelStorage.java    # Atomic asset extraction, fallback downloader & local import
│   ├── TinyAsrEngine.java          # 16 kHz AudioRecord, audio queue, model cache & idle eviction
│   ├── TinyAsrEditorSession.java   # Verified common-prefix diffing (prevents duplicate partials)
│   ├── TinyAsrVoiceOverlay.java    # Material 3 floating voice bar (Dark/Light & RTL aware)
│   ├── TinyAsrRuntime.java         # Bytecode hook entrypoints (LatinIME + SoftKeyboardView)
│   └── TinyAsrSettingsFeature.java # Full TinyASR settings & 75-language model manager screen
└── patches/.../features/tinyasr/
    ├── GboardTinyAsrBytecodePatch.kt # Version-agnostic LatinIME & SoftKeyboardView hooks
    └── GboardTinyAsrResourcePatch.kt # Injects libtinyasr_jni.so, model assets & permissions
```

</div>

<div dir="rtl">

## راهنمای بیلد محلی

### ویندوز (PowerShell)

برای ساخت `libtinyasr_jni.so`، دریافت مدل‌های پایه، اجرای تست‌ها و تولید `patches/PixelBoard.mpp`:

</div>

<div dir="ltr">

```powershell
.\build.ps1 -Rebuild
```

</div>

<div dir="rtl">

برای تولید APK نهایی با ارائه فایل پایه Gboard `arm64-v8a` (`.apk` یا `.apkm`):

</div>

<div dir="ltr">

```powershell
.\build.ps1 -Rebuild -InputApk "input\gboard-18.8.4.apkm"
```

</div>

<div dir="rtl">

### لینوکس / macOS

</div>

<div dir="ltr">

```bash
./build.sh --rebuild "/path/to/gboard-18.8.4.apkm"
```

</div>

<div dir="rtl">

## مجوزها و قدردانی

- کد پچ‌های PixelBoard تحت مجوز **GNU GPLv3** منتشر شده است.
- موتور و مدل‌های **tinyasr** اثر [@dkaraush](https://github.com/dkaraush/tinyasr) تحت مجوز **Apache License 2.0** هستند.
- تشخیص فعالیت گفتار از **Silero VAD** (مجوز MIT) استفاده می‌کند.

</div>
