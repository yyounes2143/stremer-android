package com.streamer.android.ui.theme

import androidx.annotation.FontRes
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.streamer.android.R

import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontVariation

@OptIn(ExperimentalTextApi::class)
private fun singleResFamily(@FontRes resId: Int): FontFamily = FontFamily(
    Font(resId, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(resId, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(resId, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
    Font(resId, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700)))
)

val CairoFontFamily = singleResFamily(R.font.cairo)
val TajawalFontFamily = singleResFamily(R.font.tajawal)
val AlmaraiFontFamily = singleResFamily(R.font.almarai)
val NotoArabicFontFamily = singleResFamily(R.font.noto_sans_arabic)
val AmiriFontFamily = singleResFamily(R.font.amiri)
val IbmPlexArabicFontFamily = singleResFamily(R.font.ibm_plex_sans_arabic)
val AlexandriaFontFamily = singleResFamily(R.font.alexandria)
val ReadexProFontFamily = singleResFamily(R.font.readex_pro)
val RubikFontFamily = singleResFamily(R.font.rubik)
val ChangaFontFamily = singleResFamily(R.font.changa)
val ElMessiriFontFamily = singleResFamily(R.font.el_messiri)
val MadaFontFamily = singleResFamily(R.font.mada)
val LalezarFontFamily = singleResFamily(R.font.lalezar)
val ArefRuqaaFontFamily = singleResFamily(R.font.aref_ruqaa)
val HarmattanFontFamily = singleResFamily(R.font.harmattan)
val NotoKufiArabicFontFamily = singleResFamily(R.font.noto_kufi_arabic)
val NotoNaskhArabicFontFamily = singleResFamily(R.font.noto_naskh_arabic)
val VazirmatnFontFamily = singleResFamily(R.font.vazirmatn)
val MarkaziTextFontFamily = singleResFamily(R.font.markazi_text)
val ScheherazadeNewFontFamily = singleResFamily(R.font.scheherazade_new)
val MarheyFontFamily = singleResFamily(R.font.marhey)
val BalooBhaijaan2FontFamily = singleResFamily(R.font.baloo_bhaijaan_2)
val LemonadaFontFamily = singleResFamily(R.font.lemonada)
val LateefFontFamily = singleResFamily(R.font.lateef)

val OutfitFontFamily = FontFamily(
    Font(R.font.outfit, FontWeight.Normal),
    Font(R.font.outfit, FontWeight.SemiBold),
    Font(R.font.outfit, FontWeight.Bold)
)

data class SubtitleFontOption(
    val id: Int,
    val labelAr: String,
    val labelEn: String,
    val styleTagAr: String,
    val styleTagEn: String,
    val mpvFontName: String,
    val ttfFileName: String,
    @FontRes val resId: Int,
    val fontFamily: FontFamily
)

/**
 * Centralized catalog of 24 bundled Arabic-first fonts (with full Arabic + Latin glyph coverage)
 * shared across Jetpack Compose subtitles, Settings font picker, and native libmpv/libass.
 * IDs 0..4 are preserved identically for full backwards compatibility with saved preferences.
 */
object SubtitleFontCatalog {
    val all: List<SubtitleFontOption> = listOf(
        SubtitleFontOption(0, "القاهرة", "Cairo", "عصري متوازن", "Modern Sans", "Cairo", "Cairo.ttf", R.font.cairo, CairoFontFamily),
        SubtitleFontOption(1, "تجوّل", "Tajawal", "ناعم ومريح", "Clean Soft", "Tajawal", "Tajawal.ttf", R.font.tajawal, TajawalFontFamily),
        SubtitleFontOption(2, "المراعي", "Almarai", "واضح وحاد", "Crisp Clear", "Almarai", "Almarai.ttf", R.font.almarai, AlmaraiFontFamily),
        SubtitleFontOption(3, "نوتو عربي", "Noto Sans Arabic", "قياسي شامل", "Universal", "Noto Sans Arabic", "NotoSansArabic.ttf", R.font.noto_sans_arabic, NotoArabicFontFamily),
        SubtitleFontOption(4, "أميري", "Amiri", "نسخ أدبي", "Classic Naskh", "Amiri", "Amiri.ttf", R.font.amiri, AmiriFontFamily),
        SubtitleFontOption(5, "آي بي إم بلكس", "IBM Plex Sans Arabic", "سينمائي احترافي", "Cinema Pro", "IBM Plex Sans Arabic", "IBMPlexSansArabic.ttf", R.font.ibm_plex_sans_arabic, IbmPlexArabicFontFamily),
        SubtitleFontOption(6, "الإسكندرية", "Alexandria", "هندسي عصري", "Geometric", "Alexandria", "Alexandria.ttf", R.font.alexandria, AlexandriaFontFamily),
        SubtitleFontOption(7, "ريدكس برو", "Readex Pro", "فائق الوضوح", "High Legibility", "Readex Pro", "ReadexPro.ttf", R.font.readex_pro, ReadexProFontFamily),
        SubtitleFontOption(8, "روبيك", "Rubik", "مستدير أنيق", "Rounded", "Rubik", "Rubik.ttf", R.font.rubik, RubikFontFamily),
        SubtitleFontOption(9, "تشانغا", "Changa", "عريض سينمائي", "Bold Cinema", "Changa", "Changa.ttf", R.font.changa, ChangaFontFamily),
        SubtitleFontOption(10, "المسيري", "El Messiri", "حديث فاخر", "Editorial", "El Messiri", "ElMessiri.ttf", R.font.el_messiri, ElMessiriFontFamily),
        SubtitleFontOption(11, "مدى", "Mada", "بسيط وخفيف", "Minimal", "Mada", "Mada.ttf", R.font.mada, MadaFontFamily),
        SubtitleFontOption(12, "لاله‌زار", "Lalezar", "عناوين جريء", "Bold Display", "Lalezar", "Lalezar.ttf", R.font.lalezar, LalezarFontFamily),
        SubtitleFontOption(13, "عارف رقعة", "Aref Ruqaa", "خط رقعة", "Ruqaa Callig.", "Aref Ruqaa", "ArefRuqaa.ttf", R.font.aref_ruqaa, ArefRuqaaFontFamily),
        SubtitleFontOption(14, "هارماتان", "Harmattan", "نسخ ناعم", "Soft Naskh", "Harmattan", "Harmattan.ttf", R.font.harmattan, HarmattanFontFamily),
        SubtitleFontOption(15, "نوتو كوفي", "Noto Kufi Arabic", "كوفي هندسي", "Kufi Style", "Noto Kufi Arabic", "NotoKufiArabic.ttf", R.font.noto_kufi_arabic, NotoKufiArabicFontFamily),
        SubtitleFontOption(16, "نوتو نسخ", "Noto Naskh Arabic", "نسخ كلاسيكي", "Naskh Style", "Noto Naskh Arabic", "NotoNaskhArabic.ttf", R.font.noto_naskh_arabic, NotoNaskhArabicFontFamily),
        SubtitleFontOption(17, "وزيرمتن", "Vazirmatn", "نظيف للقراءة", "Clean Screen", "Vazirmatn", "Vazirmatn.ttf", R.font.vazirmatn, VazirmatnFontFamily),
        SubtitleFontOption(18, "مركزي", "Markazi Text", "نسخ حديث", "Modern Naskh", "Markazi Text", "MarkaziText.ttf", R.font.markazi_text, MarkaziTextFontFamily),
        SubtitleFontOption(19, "شهرزاد الجديد", "Scheherazade New", "تراثي أصيل", "Traditional", "Scheherazade New", "ScheherazadeNew.ttf", R.font.scheherazade_new, ScheherazadeNewFontFamily),
        SubtitleFontOption(20, "مرحي", "Marhey", "فني مميز", "Artistic", "Marhey", "Marhey.ttf", R.font.marhey, MarheyFontFamily),
        SubtitleFontOption(21, "بالو بيجان", "Baloo Bhaijaan 2", "دائري عريض", "Friendly Bold", "Baloo Bhaijaan 2", "BalooBhaijaan2.ttf", R.font.baloo_bhaijaan_2, BalooBhaijaan2FontFamily),
        SubtitleFontOption(22, "ليمونادة", "Lemonada", "حيوي ومرن", "Playful", "Lemonada", "Lemonada.ttf", R.font.lemonada, LemonadaFontFamily),
        SubtitleFontOption(23, "لطيف", "Lateef", "نسخ رقيق", "Light Naskh", "Lateef", "Lateef.ttf", R.font.lateef, LateefFontFamily)
    )

    val maxId: Int = all.last().id

    fun byId(fontId: Int): SubtitleFontOption =
        all.firstOrNull { it.id == fontId } ?: all.first()
}

fun subtitleFontFamilyForId(fontId: Int): FontFamily =
    SubtitleFontCatalog.byId(fontId).fontFamily

fun subtitleFontLabelForId(fontId: Int, isArabic: Boolean): String {
    val opt = SubtitleFontCatalog.byId(fontId)
    return if (isArabic) opt.labelAr else opt.labelEn
}

val StreamerTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.3).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 23.sp,
        lineHeight = 31.sp,
        letterSpacing = (-0.2).sp
    ),
    headlineSmall = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 19.sp,
        lineHeight = 27.sp
    ),
    titleLarge = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        lineHeight = 25.sp
    ),
    titleMedium = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 23.sp
    ),
    titleSmall = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 24.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp
    ),
    labelLarge = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp
    ),
    labelMedium = TextStyle(
        fontFamily = CairoFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 15.sp
    ),
    labelSmall = TextStyle(
        fontFamily = OutfitFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.5.sp,
        lineHeight = 13.sp
    )
)
