"""Render Arabic title cards / side panels for the demo videos with Chromium (correct Arabic shaping)."""
import asyncio, json, sys
from playwright.async_api import async_playwright

CSS = """
*{box-sizing:border-box;margin:0}
body{width:%dpx;height:%dpx;overflow:hidden;font-family:'Noto Kufi Arabic','Noto Sans Arabic','DejaVu Sans',Tahoma,sans-serif;
 background:radial-gradient(1200px 700px at 80%% 10%%,#123a33 0%%,#0b1220 55%%,#070b14 100%%);color:#e2e8f0;direction:rtl}
.logo{width:84px;height:84px;border-radius:22px;background:linear-gradient(145deg,#132036,#0b1220);display:grid;place-items:center;
 box-shadow:inset 0 0 0 1px #273449,0 10px 30px rgba(14,165,233,.25)}
.acc{background:linear-gradient(90deg,#34d399,#0ea5e9);-webkit-background-clip:text;color:transparent}
.chip{display:inline-block;padding:6px 14px;border-radius:999px;border:1px solid #2b3b55;color:#9fb0c8;font-size:20px;margin:4px}
"""
SHIELD = """<svg viewBox="0 0 48 48" width="58" height="58"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#34d399"/><stop offset="1" stop-color="#0ea5e9"/></linearGradient></defs>
<path d="M24 3l17 6v13c0 11-7.3 19.4-17 23C14.3 41.4 7 33 7 22V9z" fill="url(#g)"/><path d="M13 24c3-5 7-7.5 11-7.5S32 19 35 24c-3 5-7 7.5-11 7.5S16 29 13 24z" fill="#0b1220" opacity=".85"/>
<circle cx="24" cy="24" r="3.6" fill="#a7f3d0"/><path d="M12 33L36 15" stroke="#0b1220" stroke-width="3" stroke-linecap="round"/></svg>"""

def title_card(W, H, title, sub, chips, note=""):
    return f"""<div style="height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;gap:22px">
<div class="logo">{SHIELD}</div><div style="font-size:64px;font-weight:800">ستر <span class="acc">Satter</span></div>
<div style="font-size:30px;color:#cbd5e1">{title}</div><div style="font-size:22px;color:#8a9bb4;max-width:{W-200}px;line-height:1.7">{sub}</div>
<div>{''.join(f'<span class="chip">{c}</span>' for c in chips)}</div><div style="font-size:16px;color:#64748b;margin-top:10px">{note}</div></div>"""

def phone_panel(W, H, step, total, title, lines):
    # left: phone frame (screen area filled later by ffmpeg); right: explanation
    sx, sy, sw, sh = 120, 30, 297, 660
    return f"""<div style="position:absolute;left:{sx-12}px;top:{sy-12}px;width:{sw+24}px;height:{sh+24}px;border-radius:34px;background:#05080f;
 box-shadow:0 0 0 2px #2b3b55,0 25px 60px rgba(0,0,0,.6)"></div>
<div style="position:absolute;right:60px;left:{sx+sw+80}px;top:70px;bottom:60px;display:flex;flex-direction:column;gap:18px">
 <div style="display:flex;align-items:center;gap:14px"><div class="logo" style="width:56px;height:56px;border-radius:16px">{SHIELD.replace('58','38')}</div>
  <div style="font-size:26px;font-weight:800">ستر <span class="acc">Android</span></div>
  <div dir="ltr" style="margin-right:auto;font-size:18px;color:#64748b">{step} / {total}</div></div>
 <div style="font-size:40px;font-weight:800;line-height:1.35">{title}</div>
 <div style="font-size:24px;color:#cbd5e1;line-height:1.75">{'<br>'.join(lines)}</div>
 <div style="margin-top:auto;height:6px;border-radius:3px;background:#1e293b"><div style="height:6px;border-radius:3px;width:{int(100*step/total)}%;background:linear-gradient(90deg,#0ea5e9,#34d399)"></div></div>
</div>"""

ANDROID_STEPS = [
    ("واجهة الإعدادات", ["كل الإعدادات في شاشة واحدة بالعربي.", "الحالة في الأعلى: الطبقة مفعّلة؟ يعمل؟ آخر زمن تحليل."]),
    ("اختر ماذا تخفي", ["👩 النساء أو 👨 الرجال، والعري الظاهر عليهم.", "يمكن اختيار أكثر من هدف معًا."]),
    ("النطاق والأسلوب", ["النطاق: الجسم، الوجه فقط، أو الشاشة كاملة.", "الأسلوب: ضبابي، بكسلة، أو لون مصمت + الشدة."]),
    ("الصرامة", ["متساهل: يخفي ما هو مؤكد فقط.", "متوازن: يخفي إلا إذا كان واثقًا من الجنس الآخر.", "صارم: يخفي أيضًا من لا يظهر وجهه."]),
    ("التشغيل", ["اضغط «تشغيل ستر» ووافق على تسجيل الشاشة.", "طبقة الإخفاء تعمل عبر إمكانية الوصول (للرسم فقط)."]),
    ("فوق أي تطبيق: صور وفيديو", ["هنا شاشة تجربة فيها فيديو وصور.", "نفس الشيء يحدث فوق واتساب ويوتيوب والمعرض.", "على المحاكي البطيء يتأخر التحليل عدة ثوانٍ."]),
    ("أثناء التمرير", ["عند التمرير يُعاد التحليل للمحتوى الجديد.", "المنطقة المخفية تبقى ما دام محيطها لم يتغير."]),
    ("تغيير الأسلوب", ["غيّر إلى «بكسلة» فيُطبَّق فورًا على الشاشة."]),
]

async def main(out):
    async with async_playwright() as p:
        b = await p.chromium.launch(executable_path=sys.argv[2] if len(sys.argv) > 2 else None)
        async def shot(html, W, H, path):
            pg = await b.new_page(viewport={"width": W, "height": H})
            await pg.set_content(f"<html><head><meta charset='utf-8'><style>{CSS % (W, H)}</style></head><body>{html}</body></html>")
            await pg.wait_for_timeout(300); await pg.screenshot(path=path); await pg.close()
        # Android: 1280x720 panels
        n = len(ANDROID_STEPS)
        for i, (t, lines) in enumerate(ANDROID_STEPS, 1):
            await shot(phone_panel(1280, 720, i, n, t, lines), 1280, 720, f"{out}/android_step{i:02d}.png")
        await shot(title_card(1280, 720, "تطبيق أندرويد: يُخفي النساء أو الرجال فوق كل التطبيقات",
                              "يلتقط الشاشة بموافقتك، ويحلّلها بالذكاء الاصطناعي على الهاتف، ويرسم طبقة بلور فوق الأشخاص المستهدفين في أي صورة أو فيديو.",
                              ["واتساب", "يوتيوب", "المعرض", "المتصفح", "بدون إنترنت"]), 1280, 720, f"{out}/android_title.png")
        await shot(title_card(1280, 720, "كل التحليل على هاتفك",
                              "التطبيق لا يملك صلاحية الإنترنت أصلًا — لا تُرسل أي صورة خارج الجهاز.",
                              ["github.com/sedek2015-afk/Satter-android2026"], "سُجّل على محاكي أندرويد بدون كرت شاشة؛ على الهاتف الحقيقي التحليل أسرع."), 1280, 720, f"{out}/android_end.png")
        # Web: 1280x800 cards
        await shot(title_card(1280, 800, "إضافة المتصفح: تُخفي النساء أو الرجال في الصور والفيديو",
                              "ذكاء اصطناعي داخل متصفحك عبر WebGPU — يعمل على كل المواقع: يوتيوب، إنستغرام، الأخبار، البحث.",
                              ["Chrome", "Edge", "Brave", "Opera", "Firefox (تجريبي)"]), 1280, 800, f"{out}/web_title.png")
        await shot(title_card(1280, 800, "التثبيت في دقيقة",
                              "1) نزّل satter-chromium.zip وفك الضغط &nbsp;·&nbsp; 2) افتح chrome://extensions &nbsp;·&nbsp; 3) فعّل «وضع المطوّر» &nbsp;·&nbsp; 4) Load unpacked واختر المجلد",
                              ["⚡ WebGPU", "🐢 WASM احتياطي"]), 1280, 800, f"{out}/web_install.png")
        await shot(title_card(1280, 800, "كل التحليل داخل متصفحك",
                              "لا خوادم، لا حسابات، لا تتبع — النماذج ومحرك التشغيل مضمّنة داخل الإضافة.",
                              ["github.com/sedek2015-afk/Satter-Web2027-extention"], "سُجّل على خادم بدون كرت شاشة؛ مقاطع الانتظار والفيديو مسرّعة."), 1280, 800, f"{out}/web_end.png")

asyncio.run(main(sys.argv[1]))
