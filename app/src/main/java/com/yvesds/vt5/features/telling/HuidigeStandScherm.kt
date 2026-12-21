package com.yvesds.vt5.features.telling

import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.yvesds.vt5.R
import com.yvesds.vt5.databinding.SchermHuidigeStandBinding
import com.yvesds.vt5.utils.SeizoenUtils

/**
 * HuidigeStandScherm
 *
 * Overzichtsscherm dat de huidige soorten en aantallen toont in een overzichtelijke tabel:
 * Soortnaam | Totaal | Hoofdrichting | Terug | Lokaal
 * De labels voor de trekrichtingen zijn seizoensafhankelijk (ZW/NO of NO/ZW) op basis van
 * de telling-datum ([EXTRA_TELLING_BEGINTIJD_EPOCH]).
 */
class HuidigeStandScherm : AppCompatActivity() {

    companion object {
        const val EXTRA_SOORT_IDS = "extra_soort_ids"
        const val EXTRA_SOORT_NAMEN = "extra_soort_namen"
        const val EXTRA_SOORT_AANTALLEN_MAIN = "extra_soort_aantallen_main"
        const val EXTRA_SOORT_AANTALLEN_RETURN = "extra_soort_aantallen_return"
        const val EXTRA_SOORT_AANTALLEN_LOCAL = "extra_soort_aantallen_local"

        /** Telling start time (begintijd) as epoch seconds for correct season determination */
        const val EXTRA_TELLING_BEGINTIJD_EPOCH = "extra_telling_begintijd_epoch"
    }

    private lateinit var binding: SchermHuidigeStandBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermHuidigeStandBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isTablet = resources.configuration.smallestScreenWidthDp >= 600
        val cellPadH = dpToPx(if (isTablet) 12 else 6)
        val cellPadV = dpToPx(if (isTablet) 10 else 7)
        val headerTextSp = if (isTablet) 16f else 13f
        val bodyTextSp = if (isTablet) 16f else 13.5f

        val titleColor = ContextCompat.getColor(this, R.color.vt5_glass_title_text)
        val subtitleColor = ContextCompat.getColor(this, R.color.vt5_glass_subtitle_text)
        val returnColor = ContextCompat.getColor(this, R.color.vt5_glass_cyan_bright)
        val localColor = ContextCompat.getColor(this, R.color.vt5_orange)
        val dividerColor = ContextCompat.getColor(this, R.color.vt5_glass_divider)

        // Determine season-based labels using the telling date (not current system date)
        val begintijdEpoch = intent.getLongExtra(EXTRA_TELLING_BEGINTIJD_EPOCH, -1L)
        val isZwSeizoen = if (begintijdEpoch > 0) {
            SeizoenUtils.isZwSeizoen(begintijdEpoch)
        } else {
            SeizoenUtils.isZwSeizoen()
        }
        val mainLabel = if (isZwSeizoen) "ZW" else "NO"
        val returnLabel = if (isZwSeizoen) "NO" else "ZW"

        val table = binding.tableSoorten

        // Header row: Soortnaam | Totaal | mainLabel | returnLabel | Lokaal
        val header = TableRow(this).apply {
            layoutParams = TableLayout.LayoutParams(
                TableLayout.LayoutParams.MATCH_PARENT,
                TableLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, cellPadV / 2, 0, cellPadV / 2)
        }
        header.addView(makeHeaderCell(getString(R.string.huidige_stand_col_species), Gravity.START, titleColor, headerTextSp, cellPadH, cellPadV))
        header.addView(makeHeaderCell(getString(R.string.huidige_stand_col_total), Gravity.END, titleColor, headerTextSp, cellPadH, cellPadV))
        header.addView(makeHeaderCell(mainLabel, Gravity.END, titleColor, headerTextSp, cellPadH, cellPadV))
        header.addView(makeHeaderCell(returnLabel, Gravity.END, returnColor, headerTextSp, cellPadH, cellPadV))
        header.addView(makeHeaderCell(getString(R.string.huidige_stand_col_local), Gravity.END, localColor, headerTextSp, cellPadH, cellPadV))
        table.addView(header)

        // Subtle divider below header for sunlight legibility
        table.addView(
            View(this).apply {
                layoutParams = TableLayout.LayoutParams(TableLayout.LayoutParams.MATCH_PARENT, dpToPx(1))
                setBackgroundColor(dividerColor)
            }
        )

        // Read extras (countsLocal is optional for backward compatibility)
        val ids = intent.getStringArrayListExtra(EXTRA_SOORT_IDS) ?: arrayListOf()
        val names = intent.getStringArrayListExtra(EXTRA_SOORT_NAMEN) ?: arrayListOf()
        val countsMain = intent.getStringArrayListExtra(EXTRA_SOORT_AANTALLEN_MAIN) ?: arrayListOf()
        val countsReturn = intent.getStringArrayListExtra(EXTRA_SOORT_AANTALLEN_RETURN) ?: arrayListOf()
        val countsLocal = intent.getStringArrayListExtra(EXTRA_SOORT_AANTALLEN_LOCAL)

        val n = listOf(ids.size, names.size, countsMain.size, countsReturn.size).minOrNull() ?: 0

        var totalSum = 0
        var mainSum = 0
        var returnSum = 0
        var localSum = 0

        for (i in 0 until n) {
            val name = names[i]
            val countMain = countsMain[i].toIntOrNull() ?: 0
            val countReturn = countsReturn[i].toIntOrNull() ?: 0
            val countLocal = countsLocal?.getOrNull(i)?.toIntOrNull() ?: 0
            val total = countMain + countReturn + countLocal

            totalSum += total
            mainSum += countMain
            returnSum += countReturn
            localSum += countLocal

            val row = TableRow(this).apply {
                layoutParams = TableLayout.LayoutParams(
                    TableLayout.LayoutParams.MATCH_PARENT,
                    TableLayout.LayoutParams.WRAP_CONTENT
                )
            }

            row.addView(makeBodyCell(name, Gravity.START, titleColor, false, bodyTextSp, cellPadH, cellPadV))
            row.addView(makeBodyCell(total.toString(), Gravity.END, titleColor, true, bodyTextSp, cellPadH, cellPadV))
            row.addView(makeBodyCell(countMain.toString(), Gravity.END, if (countMain > 0) titleColor else subtitleColor, false, bodyTextSp, cellPadH, cellPadV))
            row.addView(makeBodyCell(countReturn.toString(), Gravity.END, if (countReturn > 0) returnColor else subtitleColor, countReturn > 0, bodyTextSp, cellPadH, cellPadV))
            row.addView(makeBodyCell(countLocal.toString(), Gravity.END, if (countLocal > 0) localColor else subtitleColor, countLocal > 0, bodyTextSp, cellPadH, cellPadV))

            table.addView(row)
        }

        binding.tvTotals.text = getString(
            R.string.huidige_stand_totals_dynamic_with_local,
            totalSum,
            mainLabel,
            mainSum,
            returnLabel,
            returnSum,
            localSum
        )

        binding.btnOkHuidigeStand.setOnClickListener {
            finish()
        }
    }

    private fun makeHeaderCell(
        text: String,
        gravity: Int,
        color: Int,
        textSizeSp: Float,
        padH: Int,
        padV: Int
    ): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(padH, padV, padH, padV)
            this.gravity = gravity
            maxLines = 1
        }
    }

    private fun makeBodyCell(
        text: String,
        gravity: Int,
        color: Int,
        bold: Boolean,
        textSizeSp: Float,
        padH: Int,
        padV: Int
    ): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            setTypeface(typeface, if (bold) Typeface.BOLD else Typeface.NORMAL)
            setPadding(padH, padV, padH, padV)
            this.gravity = gravity
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).toInt()
}
