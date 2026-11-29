package dev.russell.moodsampler.ui.dashboard.charts

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

class DateLabelPlanTest {

    private fun labeled(points: Int): List<Int> {
        val plan = dateLabelPlan(points)
        return (plan.offset until points step plan.spacing).toList()
    }

    @Test
    fun `the newest point is always labeled`() {
        for (points in 1..500) {
            assertWithMessage("$points points").that(labeled(points).last()).isEqualTo(points - 1)
        }
    }

    @Test
    fun `never more labels than fit`() {
        for (points in 1..500) {
            assertWithMessage("$points points").that(labeled(points).size).isAtMost(MAX_DATE_LABELS)
        }
    }

    @Test
    fun `a series of two or more points gets at least two labels`() {
        for (points in 2..500) {
            assertWithMessage("$points points").that(labeled(points).size).isAtLeast(2)
        }
    }

    @Test
    fun `the oldest label is on the left edge or well inside it`() {
        for (points in 1..500) {
            val plan = dateLabelPlan(points)
            assertWithMessage("$points points")
                .that(plan.offset == 0 || plan.offset * 3 >= plan.spacing * 2)
                .isTrue()
        }
    }

    @Test
    fun `two weeks label the newest day and every third before it`() {
        // 14 days: a label on index 1 would be cut off at the left edge, so it starts at 4.
        assertThat(labeled(14)).containsExactly(4, 7, 10, 13).inOrder()
        assertThat(labeled(15)).containsExactly(2, 5, 8, 11, 14).inOrder()
    }

    @Test
    fun `short series label every point`() {
        assertThat(labeled(1)).containsExactly(0)
        assertThat(labeled(2)).containsExactly(0, 1).inOrder()
        assertThat(labeled(5)).containsExactly(0, 1, 2, 3, 4).inOrder()
    }
}
