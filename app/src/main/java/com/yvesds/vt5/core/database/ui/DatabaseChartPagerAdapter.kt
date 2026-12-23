package com.yvesds.vt5.core.database.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.databinding.PageDbChartMultiYearBinding
import com.yvesds.vt5.databinding.PageDbChartSpeciesBinding
import com.yvesds.vt5.databinding.PageDbChartWeekBinding

/**
 * Lichtgewicht 3-pagina ViewPager2-adapter voor de week-, meerjaren- en soort-evolutiegrafiek
 * in DatabaseBeheerScherm.
 */
class DatabaseChartPagerAdapter(
    private val onWeekPageReady: (PageDbChartWeekBinding) -> Unit,
    private val onMultiYearPageReady: (PageDbChartMultiYearBinding) -> Unit,
    private val onSpeciesPageReady: (PageDbChartSpeciesBinding) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        const val PAGE_WEEK = 0
        const val PAGE_MULTI_YEAR = 1
        const val PAGE_SPECIES = 2
        private const val PAGE_COUNT = 3
    }

    var weekBinding: PageDbChartWeekBinding? = null
        private set

    var multiYearBinding: PageDbChartMultiYearBinding? = null
        private set

    var speciesBinding: PageDbChartSpeciesBinding? = null
        private set

    override fun getItemCount(): Int = PAGE_COUNT

    override fun getItemViewType(position: Int): Int = position

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            PAGE_WEEK -> WeekViewHolder(PageDbChartWeekBinding.inflate(inflater, parent, false))
            PAGE_MULTI_YEAR -> MultiYearViewHolder(PageDbChartMultiYearBinding.inflate(inflater, parent, false))
            else -> SpeciesViewHolder(PageDbChartSpeciesBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is WeekViewHolder -> {
                weekBinding = holder.binding
                onWeekPageReady(holder.binding)
            }
            is MultiYearViewHolder -> {
                multiYearBinding = holder.binding
                onMultiYearPageReady(holder.binding)
            }
            is SpeciesViewHolder -> {
                speciesBinding = holder.binding
                onSpeciesPageReady(holder.binding)
            }
        }
    }

    private class WeekViewHolder(val binding: PageDbChartWeekBinding) : RecyclerView.ViewHolder(binding.root)
    private class MultiYearViewHolder(val binding: PageDbChartMultiYearBinding) : RecyclerView.ViewHolder(binding.root)
    private class SpeciesViewHolder(val binding: PageDbChartSpeciesBinding) : RecyclerView.ViewHolder(binding.root)
}
