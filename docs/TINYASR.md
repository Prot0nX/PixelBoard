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

```text
tinyasr-jni/
├── vendor/tinyasr/              # سورس Rust بدون وابستگی خارجی (dkaraush/tinyasr)
├── jni/tinyasr_jni.c            # پل JNI با پین‌کردن هسته‌های پرقدرت (big cores) و ساعت یکنواخت
├── build-android.ps1            # اسکریپت کامپایل libtinyasr_jni.so در ویندوز
└── build-android.sh             # اسکریپت کامپایل libtinyasr_jni.so در لینوکس/مک و CI

tools/
├── fetch_tinyasr_models.py      # دریافت و اعتبارسنجی مدل‌های پیش‌فرض در زمان بیلد
└── sanitize_apk_resources.py    # تضمین ذخیره غیرفشرده (ZIP_STORED) فایل‌های .so و zipalign -P 16

pixelboard-patches/
├── extensions/extension/.../tinyasr/
│   ├── TinyAsrNative.java       # لایه JNI ایمن با قابلیت تست واحد
│   ├── TinyAsrModelCatalog.java # کاتالوگ ۷۵ زبان و نرمال‌سازی تگ‌های BCP-47
│   ├── TinyAsrSettings.java     # تنظیمات درون‌فرآیندی بدون نیاز به ری‌استارت
│   ├── TinyAsrEventParser.java  # پارسر رویدادهای JSON (commit / partial / replace / eou)
│   ├── TinyAsrModelStorage.java # استخراج اتمیک از assets، دانلودر با Fallback و ایمپورت محلی
│   ├── TinyAsrEngine.java       # ضبط صوت ۱۶ کیلوهرتز، صف صوتی، کش مدل و آزادسازی خودکار رم
│   ├── TinyAsrVoiceOverlay.java # نوار صوتی شناور Material 3 هماهنگ با تم تاریک/روشن و RTL
│   ├── TinyAsrRuntime.java      # نقاط اتصال بایت‌کد (LatinIME + SoftKeyboardView) و InputConnection
│   └── TinyAsrSettingsFeature.java # صفحه کامل تنظیمات و مدیریت مدل‌ها
└── patches/.../features/tinyasr/
    ├── GboardTinyAsrBytecodePatch.kt # هوک‌های مستقل از نسخه روی LatinIME و SoftKeyboardView
    └── GboardTinyAsrResourcePatch.kt # تزریق libtinyasr_jni.so، مدل‌های assets و مجوزها
```

## راهنمای بیلد محلی

### ویندوز (PowerShell)
```powershell
# ساخت libtinyasr_jni.so، دریافت مدل‌های پایه، اجرای تست‌ها و تولید patches/PixelBoard.mpp
.\build.ps1 -Rebuild

# تولید APK نهایی با ارائه فایل پایه Gboard 18.8.4 arm64-v8a (.apk یا .apkm)
.\build.ps1 -Rebuild -InputApk "input\gboard-18.8.4.apkm"
```

### لینوکس / macOS
```bash
./build.sh --rebuild "/path/to/gboard-18.8.4.apkm"
```

## مجوزها و قدردانی
- کد پچ‌های PixelBoard تحت مجوز **GNU GPLv3** منتشر شده است.
- موتور و مدل‌های **tinyasr** اثر [@dkaraush](https://github.com/dkaraush/tinyasr) تحت مجوز **Apache License 2.0** هستند.
- تشخیص فعالیت گفتار از **Silero VAD** (مجوز MIT) استفاده می‌کند.
