/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.view.View
import android.widget.RemoteViews
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.hasSameDisplayValues
import me.kavishdevar.librepods.presentation.utils.displayReading
import me.kavishdevar.librepods.presentation.activities.MainActivity

class BatteryWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context, readings.orEmpty()))
    }

    companion object {
        // Keep only the current display data, never a service or a persisted previous pair.
        @Volatile private var readings: Set<Battery>? = null

        internal fun publish(context: Context, battery: Set<Battery>) {
            if (readings?.hasSameDisplayValues(battery) == true) return
            readings = battery
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, BatteryWidget::class.java))
            if (ids.isNotEmpty()) manager.updateAppWidget(ids, views(context, battery))
        }

        private fun views(context: Context, battery: Set<Battery>) =
            RemoteViews(context.packageName, R.layout.battery_widget).apply {
                setOnClickPendingIntent(R.id.battery_widget, PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                ))

                fun display(label: Int, bar: Int, icon: Int, level: Int?, charging: Boolean) {
                    val percent = level?.takeIf { it in 0..100 }
                    setTextViewText(label, percent?.let { "$it%" } ?: "—")
                    setProgressBar(bar, 100, percent ?: 0, false)
                    setViewVisibility(icon, if (percent != null && charging) View.VISIBLE else View.GONE)
                }

                fun earbud(component: BatteryComponent, label: Int, bar: Int, icon: Int) {
                    val reading = battery.displayReading(component)?.takeIf { it.present }
                    display(label, bar, icon, reading?.level, reading?.status?.isChargingOrManaged == true)
                }

                earbud(BatteryComponent.LEFT, R.id.left_battery_widget, R.id.left_battery_progress, R.id.left_charging_icon)
                earbud(BatteryComponent.RIGHT, R.id.right_battery_widget, R.id.right_battery_progress, R.id.right_charging_icon)
                earbud(BatteryComponent.CASE, R.id.case_battery_widget, R.id.case_battery_progress, R.id.case_charging_icon)
                val showPhone = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getBoolean("show_phone_battery_in_widget", false)
                setViewVisibility(R.id.phone_battery_widget_container, if (showPhone) View.VISIBLE else View.GONE)
                if (showPhone) {
                    val phone = context.getSystemService(BatteryManager::class.java)
                    display(R.id.phone_battery_widget, R.id.phone_battery_progress, R.id.phone_charging_icon,
                        phone.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY), phone.isCharging)
                }
            }
    }
}
