<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Store Listing — Harmony: Offline Private AI (`v3.0.1`)

Copy-paste ready listing strings in **English (`en-US`)** and **Arabic (`ar`)**, verified strictly within Google Play Console character limits (`Title <= 30`, `Short <= 80`, `Full <= 4,000`, `What's New <= 500`).

---

## English (`en-US`)

### App Title (27 / 30 chars — Trademark-Safe)
```
Harmony: Offline Private AI
```

### Short Description (76 / 80 chars)
```
Private offline 35B AI & image studio on Snapdragon: chat, vision & API Hub.
```

### Full Description (< 4,000 chars)
```
Harmony is an independent open-source app for running frontier open-weight AI privately on Android — 100% offline by default, with zero accounts, tracking, or cloud uploads. (Independent project; not affiliated with or endorsed by Alibaba Cloud, Qwen, Qualcomm, Black Forest Labs, InclusionAI, Cohere, AudarAI, Neuphonic, or Hugging Face.)

### 35B Local AI on Snapdragon NPU + GPU (Harmony V6-B)
Run a 35B Mixture-of-Experts assistant (Qwen4-35B-A3B) locally using Qualcomm Hexagon NPU + Adreno GPU acceleration. Enjoy fast streaming replies, step-by-step reasoning, multi-turn memory, coding help, and Android 16 AppFunctions / ROLE_ASSISTANT integration with zero subscriptions or internet after setup.

### On-Device Image Studio (Ming-Image-0.2-Design — On-Demand)
Generate and edit images 100% locally with our flagship open-weight pack, downloaded automatically on demand the first time you open Image Studio:
• Ming-Image-0.2-Design (MIT, FP8, 16.05 GiB): unified text-to-image, photo editing, HarfBuzz F=2 native Arabic typography, posters & photorealism (identical full-quality FP8 weights on 12 GB & 16 GB phones), plus optional Pro multi-layer RGBA packs.
• Zero cloud uploads: prompts and images never leave your phone.

### Dedicated Local API Hub & @me 11-Tool MCP Server
Turn your flagship phone into a private local AI server for desktop or on-device coding agents (pi, OpenCode, Hermes, curl):
• Disabled by default; defaults to USB loopback (127.0.0.1:8080/v1).
• Optional Local Wi-Fi / LAN mode guarded by a 128-bit Bearer token & offline QR pairing (zero location permissions).
• Built-in @me local MCP server exposes 11 Play-safe tools (4 AI + 7 explicit-confirmation phone tools) and pairs with harmony_mcp v1.1.0 for resumable Phone ↔ PC/Mac workflows.

### Vision, Day-One Arabic OCR (Waraqa) & Searchable Arabic PDF
• Built-in Waraqa v1 (Apache-2.0, bare-metal ARM64) grounds Qwen4 Vision with exact Arabic spelling, tashkeel, and numerals on photos, reads scanned PDFs (up to 30 pages) Day-One with zero extra downloads, and exports searchable Arabic PDFs (waraqa#26), paired with Waraqa Turath H=96 for classical Arabic layouts.
• Snap photos via system camera (zero CAMERA permission) or attach PDFs, Office docs, EPUBs, code, photos, and short videos. Run generated HTML/CSS/JS/SVG in a zero-network sandbox (connect-src 'none').

### Full-Duplex Bilingual Voice & Opt-In Web Research
• 100% On-Device Barge-In: interrupt mid-sentence with hardware AEC/NS and our 12 GB-safe Voice Bundle — Cohere Transcribe 2.0 Nano (Apache-2.0, 280.6 MiB; 2B Pro optional on 16 GB devices) + Audar-TTS-V1-Flash & NeuCodec Q8 (AudarAI Open v1.0 / Apache-2.0, 752.4 MiB, Arabic MSA/dialects + EN, 6 synthetic voices) — unmapped on close for 0 MB idle RAM (foreground-only mic with disclosure; zero cloud uploads).
• Opt-In Web Search & Deep Research (off by default behind consent), Offline Creative Studio (Slide-to-PPTX, Picture-to-Code), SQLite FTS5 + LSC FusedSearch, Incognito Chats, EN/AR RTL UI, Flag & Hide, and 1-tap wipe.

### Hardware & Storage Requirements (Streamlined Day-1 Core Suite)
• Tier-1 Flagships (>= 12 GB physical RAM; 16/24 GB recommended): Snapdragon 8 Elite Gen 5 (SM8850, Hexagon v81 live-silicon verified); Zero-Day Beta skeletons bundled for Snapdragon 8 / 8s Gen 5 (SM8845/SM8835, v81), 8 Elite (SM8750, v79), and 8 Elite Gen 6 / Extreme (SM8950/SM8975, v85).
• Day-1 Core Q4 Suite: ~23.4 GiB (25.1 GB; 10 SHA-256-verified artifacts / 11 files — Core Brain 22.0 GiB + Voice 1.0 GiB + Reflex/OCR Pro 0.4 GiB). Image Studio (Ming-Image-0.2-Design, 16.05 GiB) downloads lazily on first use (~39.4 GiB combined).
• Other devices or < 12 GB RAM: runs 0-download Interactive Demo, built-in Waraqa Arabic OCR, BYOM, or Custom HTTPS endpoints.
```

### What's New in `v3.0.1` (< 500 chars)
```
• Faster Day-1 Setup (~23.4 GiB / 25.1 GB): Image Studio (16.05 GiB Ming-Image-0.2-Design) now downloads lazily on first use, and default setup uses a single clean Q4 Engram.
• Comprehensive Security & Engine Hardening: resolved 193 audited issues across Android, Hexagon/ARM64 C11 engines, and harmony_mcp (TLS TOFU pinning, SSRF/CORS/XSS hardening, WCAG 2.2 AA, RTL/BiDi polish, stack canaries & sanitizer gates).
• Cleaner GitHub Sideload flavor with zero GMS/MLKit dependencies.
```

---

## Arabic (`ar`) — العربية

### عنوان التطبيق (25 / 30 حرفاً — متوافق مع العلامات التجارية)
```
هارموني: ذكاء اصطناعي خاص
```

### الوصف المختصر (78 / 80 حرفاً)
```
ذكاء اصطناعي 35B وتوليد صور دون إنترنت على Snapdragon: محادثة ورؤية وAPI محلي.
```

### الوصف الكامل (< 4,000 حرف)
```
هارموني هو تطبيق مفتوح المصدر ومستقل لتشغيل نماذج الذكاء الاصطناعي مفتوحة الأوزان بخصوصية تامة على هاتفك الأندرويد — يعمل دون إنترنت افتراضياً، بدون حسابات، بدون تتبع، وبدون رفع محادثاتك إلى أي خادم سحابي. (هارموني مشروع مستقل وغير تابع أو معتمد من Alibaba Cloud أو Qwen أو Qualcomm أو Black Forest Labs أو InclusionAI أو Cohere أو AudarAI أو Neuphonic أو Hugging Face.)

### ذكاء اصطناعي محلي 35B بمسرّع Snapdragon NPU + GPU (محرك Harmony V6-B)
شغّل مساعداً كاملاً بـ 35 مليار معامل (Qwen4-35B-A3B) مباشرة على هاتفك بتسريع أصلي عبر معالج Qualcomm Hexagon NPU وAdreno GPU. احصل على ردود متدفقة سريعة، وتفكير متسلسل عميق، وبرمجة، وتكامل AppFunctions وROLE_ASSISTANT على أندرويد 16 بدون اشتراكات وبدون إنترنت بعد الإعداد.

### استوديو الصور المحلي (Ming-Image-0.2-Design — عند الطلب)
أنشئ وعدّل صوراً واقعية بالكامل على جهازك عبر حزمة الصور الرائدة التي تُنزَّل تلقائياً عند الطلب في أول استخدام لاستوديو الصور:
• Ming-Image-0.2-Design (ترخيص MIT، جودة FP8 الكاملة، 16.05 GiB): توليد وتعديل صور واقعية وتصاميم وخطوط عربية أصلية عبر HarfBuzz F=2 بدقة متطابقة على هواتف 12 GB و16 GB، مع حزم Pro اختيارية للطبقات المتعددة RGBA.
• خصوصية كاملة: أوامرك وصورك المولّدة لا تغادر هاتفك أبداً.

### مركز API المحلي وخادم MCP بـ 11 أداة (@me)
حوّل هاتفك الرائد إلى خادم ذكاء اصطناعي محلي خاص لأدوات البرمجة والوكلاء (pi وOpenCode وHermes وcurl):
• معطّل افتراضياً؛ يعمل على منفذ USB المحلي (127.0.0.1:8080/v1)، مع وضع Wi-Fi / LAN اختياري محمي بمفتاح Bearer 128 بت ورمز QR دون إنترنت وبدون صلاحية الموقع.
• يوفّر خادم @me المحلي 11 أداة آمنة (4 أدوات ذكاء اصطناعي + 7 أدوات هاتف بموافقة صريحة) ويقترن مع harmony_mcp v1.1.0 لمسارات عمل قابلة للاستئناف بين الهاتف والحاسوب.

### الرؤية والتعرف الضوئي العربي (ورقة) وتصدير PDF عربي قابل للبحث
• محرك ورقة المدمج (Waraqa v1، ترخيص Apache-2.0) يعزّز رؤية Qwen4 بدقة الإملاء والتشكيل والأرقام، ويقرأ ملفات PDF الممسوحة حتى 30 صفحة من اليوم الأول دون تحميل إضافي، ويصدّر ملفات PDF عربية قابلة للبحث (waraqa#26)، مع دعم Waraqa Turath H=96 للنصوص التراثية.
• التقط صوراً عبر كاميرا النظام (بدون صلاحية CAMERA) أو أرفق ملفات PDF وOffice وEPUB والأكواد والصور ومقاطع الفيديو، مع معاينة ويب معزولة تماماً عن الإنترنت (connect-src 'none').

### المحادثة الصوتية الكاملة ثنائية الاتجاه والبحث الاختياري
• مقاطعة فورية محلية 100%: تحدّث بالعربية والإنجليزية وقاطع الرد مع إلغاء صدى عتادي (AEC) وحزمة الصوت الآمنة لذاكرة 12 GB: Cohere Transcribe 2.0 Nano (Apache-2.0، ‏280.6 MiB؛ وخيار 2B Pro لأجهزة 16 GB) + Audar-TTS-V1-Flash & NeuCodec (AudarAI Open v1.0 / Apache-2.0، ‏752.4 MiB، فصحى ولهجات عربية وإنجليزي، 6 أصوات اصطناعية) مع تحرير فوري للذاكرة (صلاحية الميكروفون في الواجهة الأمامية فقط دون رفع سحابي).
• بحث الويب والبحث العميق اختياريان بعد موافقتك الصريحة، مع الاستوديو الإبداعي (PPTX وكود ويب)، بحث LSC المحلي، المحادثات المخفية، ومسح فوري للبيانات بلمسة واحدة.

### متطلبات العتاد ومساحة التخزين (حزمة اليوم الأول الأساسية)
• الأجهزة الرائدة (12 GB RAM فعلية على الأقل؛ يُنصح بـ 16 أو 24 GB): Snapdragon 8 Elite Gen 5 (SM8850، معالج Hexagon v81 مُختبر فعلياً على العتاد)، مع نوى Zero-Day Beta مدمجة لمعالجات 8 / 8s Gen 5 (SM8845/SM8835، ‏v81) و8 Elite (SM8750، ‏v79) و8 Elite Gen 6 / Extreme (SM8950/SM8975، ‏v85).
• حزمة اليوم الأول الأساسية (Q4): نحو 23.4 GiB ‏(25.1 GB، ‏10 مكونات / 11 ملفاً متحققاً بـ SHA-256: النواة 22.0 GiB + الصوت 1.0 GiB + Reflex وWaraqa Turath بحجم 0.4 GiB)، بينما يُنزَّل استوديو الصور (16.05 GiB) تلقائياً عند أول استخدام (نحو 39.4 GiB إجمالاً).
• الأجهزة الأخرى أو الأقل من 12 GB RAM: تعمل عبر المعاينة التفاعلية الفورية (بدون تحميل)، ومحرك ورقة المدمج، والنماذج المخصصة BYOM، أو خادم HTTPS مخصص.
```

### الجديد في الإصدار `v3.0.1` (< 500 حرف)
```
• إعداد يوم أول أسرع (نحو 23.4 GiB / 25.1 GB): تنزيل استوديو الصور (Ming-Image-0.2-Design بحجم 16.05 GiB) عند الطلب فقط مع اعتماد ذاكرة Q4 الافتراضية الموحدة.
• تحصين شامل للأمان والمحرك: معالجة 193 مشكلة مدققة عبر تطبيق أندرويد ومحرك Hexagon/ARM64 وخادم harmony_mcp، وتحسين دعم العربية واتجاه RTL وإمكانية الوصول WCAG 2.2 AA.
• نسخة Sideload نظيفة تماماً دون أي تبعيات GMS أو MLKit.
```
