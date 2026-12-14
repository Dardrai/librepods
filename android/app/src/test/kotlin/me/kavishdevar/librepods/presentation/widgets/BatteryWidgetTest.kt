package me.kavishdevar.librepods.presentation.widgets

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class BatteryWidgetTest {
    @Test fun newWidgetsShowTheCurrentReadingEvenWithoutABatteryChange() {
        val context = RuntimeEnvironment.getApplication()
        val manager = AppWidgetManager.getInstance(context)
        val host = shadowOf(manager)
        fun add(id: Int) {
            host.bindAppWidgetId(id, ComponentName(context, BatteryWidget::class.java))
            BatteryWidget().onUpdate(context, manager, intArrayOf(id))
        }
        fun checkReading(id: Int, level: Int?) {
            val view = host.getViewFor(id)
            assertEquals(level?.let { "$it%" } ?: "—", view.findViewById<TextView>(R.id.left_battery_widget).text.toString())
            assertEquals(level ?: 0, view.findViewById<ProgressBar>(R.id.left_battery_progress).progress)
            assertEquals(if (level == null) View.GONE else View.VISIBLE, view.findViewById<View>(R.id.left_charging_icon).visibility)
        }
        add(11)
        checkReading(11, null)
        BatteryWidget.publish(context, setOf(Battery(BatteryComponent.LEFT, 64, BatteryStatus.CHARGING)))
        add(22)
        checkReading(11, 64)
        checkReading(22, 64)
        val emptyBud = Battery(BatteryComponent.LEFT, 0, BatteryStatus.CHARGING)
        BatteryWidget.publish(context, setOf(emptyBud))
        checkReading(11, 0)
        BatteryWidget.publish(context, setOf(emptyBud.copy(status = BatteryStatus.UNKNOWN)))
        checkReading(11, null)
        BatteryWidget.publish(context, emptySet())
        checkReading(11, null)
        checkReading(22, null)
    }
}
