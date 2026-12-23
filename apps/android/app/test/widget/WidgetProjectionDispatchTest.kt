package com.lomo.app.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.glance.GlanceId
import androidx.glance.appwidget.AppWidgetId
import androidx.glance.appwidget.GlanceAppWidget
import com.lomo.app.repository.AppWidgetRepository
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.EqMatcher
import io.mockk.OfTypeMatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class WidgetProjectionDispatchTest : AppFunSpec() {
    init {
        afterEach {
            unmockkStatic(AppWidgetManager::class)
            unmockkConstructor(ComponentName::class)
            unmockkConstructor(Intent::class)
        }

        test("LomoProjectionWidgetDispatcher handles projection update broadcast without goAsync when unbound") {
            val fixture = WidgetDispatchFixture()
            val receiver = mockk<BroadcastReceiver>()
            val intent = mockk<Intent>()
            var fallbackCalls = 0
            every { intent.action } returns ACTION_WIDGET_PROJECTION_UPDATED

            LomoProjectionWidgetDispatcher(
                receiverClass = LomoWidgetReceiver::class.java,
                glanceAppWidget = mockk<GlanceAppWidget>(),
            ).onReceive(
                receiver = receiver,
                context = fixture.context,
                intent = intent,
                fallbackOnReceive = { fallbackCalls += 1 },
            )

            fallbackCalls shouldBe 0
            fixture.queriedReceivers shouldBe listOf(LomoWidgetReceiver::class.java.name)
            verify(exactly = 0) { receiver.goAsync() }
        }

        test("resolveAppWidgetId and filterBoundWidgetIds reject invalid, non-AppWidget, and unbound IDs") {
            resolveAppWidgetId(AppWidgetId(42)) shouldBe 42
            resolveAppWidgetId(AppWidgetId(AppWidgetManager.INVALID_APPWIDGET_ID)) shouldBe null
            resolveAppWidgetId(object : GlanceId {}) shouldBe null
            filterBoundWidgetIds(
                candidateIds = intArrayOf(AppWidgetManager.INVALID_APPWIDGET_ID, 3, 7, 3, 9),
                hasBoundInfo = { id -> id == 3 || id == 7 },
            ).shouldContainExactly(3, 7)
        }

        test("AppWidgetRepository queries bound AppWidgetManager IDs and skips broadcasts when none bound") {
            runTest {
                val fixture = WidgetDispatchFixture()
                AppWidgetRepository(fixture.context).updateAllWidgets()
                fixture.broadcasts shouldBe emptyList()
            }
        }

        test("AppWidgetRepository sends explicit package broadcast only for bound widget providers") {
            runTest {
                val fixture = WidgetDispatchFixture(
                    mapOf(
                        LomoTasksWidgetReceiver::class.java to intArrayOf(3),
                        LomoReviewWidgetReceiver::class.java to intArrayOf(3),
                    ),
                )
                AppWidgetRepository(fixture.context).updateAllWidgets()
                fixture.broadcasts.shouldContainExactlyInAnyOrder(
                    WidgetBroadcast(
                        ACTION_WIDGET_PROJECTION_UPDATED,
                        "com.lomo.app",
                        LomoTasksWidgetReceiver::class.java.name,
                    ),
                    WidgetBroadcast(
                        ACTION_WIDGET_PROJECTION_UPDATED,
                        "com.lomo.app",
                        LomoReviewWidgetReceiver::class.java.name,
                    ),
                )
            }
        }

        test("WidgetUpdater.updateReviewWidget broadcasts only when requested appWidgetId is bound") {
            runTest {
                val fixture = WidgetDispatchFixture(mapOf(LomoReviewWidgetReceiver::class.java to intArrayOf(9)))
                val dispatcher = StandardTestDispatcher(testScheduler)
                val dispatchers = DispatcherProvider(dispatcher)
                WidgetUpdater.updateReviewWidget(fixture.context, appWidgetId = 5, dispatcherProvider = dispatchers)
                testScheduler.advanceUntilIdle()
                fixture.broadcasts shouldBe emptyList()

                WidgetUpdater.updateReviewWidget(fixture.context, appWidgetId = 9, dispatcherProvider = dispatchers)
                testScheduler.advanceUntilIdle()
                fixture.broadcasts.shouldContainExactlyInAnyOrder(
                    WidgetBroadcast(
                        ACTION_WIDGET_PROJECTION_UPDATED,
                        "com.lomo.app",
                        LomoReviewWidgetReceiver::class.java.name,
                    ),
                )
            }
        }
    }
}

private data class WidgetBroadcast(val action: String, val packageName: String, val receiverClassName: String)

private class WidgetDispatchFixture(boundWidgets: Map<Class<out AppWidgetProvider>, IntArray> = emptyMap()) {
    val context = mockk<Context>()
    val queriedReceivers = mutableListOf<String>()
    val broadcasts = mutableListOf<WidgetBroadcast>()
    private val manager = mockk<AppWidgetManager>()
    private var packageName: String? = null
    private var component: ComponentName? = null

    init {
        val receivers = HomeWidget.entries.map { it.receiver }
        val bindings = receivers.associate { it.name to (boundWidgets[it] ?: intArrayOf()) }
        mockkStatic(AppWidgetManager::class)
        mockkConstructor(ComponentName::class)
        mockkConstructor(Intent::class)
        every { context.applicationContext } returns context
        every { context.packageName } returns "com.lomo.app"
        every { AppWidgetManager.getInstance(context) } returns manager
        receivers.forEach { receiverClass ->
            every {
                constructedWith<ComponentName>(
                    OfTypeMatcher<Context>(Context::class),
                    EqMatcher(receiverClass),
                ).className
            } returns receiverClass.name
        }
        every { manager.getAppWidgetIds(any()) } answers {
            val receiver = firstArg<ComponentName>().className
            queriedReceivers += receiver
            bindings.getValue(receiver)
        }
        every {
            constructedWith<Intent>(EqMatcher(ACTION_WIDGET_PROJECTION_UPDATED)).setPackage(any())
        } answers {
            packageName = firstArg()
            self as Intent
        }
        every {
            constructedWith<Intent>(EqMatcher(ACTION_WIDGET_PROJECTION_UPDATED)).setComponent(any())
        } answers {
            component = firstArg()
            self as Intent
        }
        every { constructedWith<Intent>(EqMatcher(ACTION_WIDGET_PROJECTION_UPDATED)).action } returns
            ACTION_WIDGET_PROJECTION_UPDATED
        every { constructedWith<Intent>(EqMatcher(ACTION_WIDGET_PROJECTION_UPDATED)).`package` } answers { packageName }
        every { constructedWith<Intent>(EqMatcher(ACTION_WIDGET_PROJECTION_UPDATED)).component } answers { component }
        every { context.sendBroadcast(any()) } answers {
            val intent = firstArg<Intent>()
            broadcasts += WidgetBroadcast(
                checkNotNull(intent.action) { "Broadcast must carry an action" },
                checkNotNull(intent.`package`) { "Broadcast must target the app package" },
                checkNotNull(intent.component) { "Broadcast must target an explicit receiver" }.className,
            )
        }
    }
}
