package com.ganesh.tvremote;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/** Home-screen widget: Power / Home / Vol− / Vol+ without opening the app. */
public final class RemoteWidgetProvider extends AppWidgetProvider {

    static final String ACTION_KEY = "com.ganesh.tvremote.WIDGET_KEY";

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        for (int id : appWidgetIds) {
            manager.updateAppWidget(id, buildViews(context));
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (intent != null && ACTION_KEY.equals(intent.getAction())) {
            int code = intent.getIntExtra("keycode", -1);
            if (code > 0) {
                RemoteService.start(context);
                RemoteService.client(context).keyevent(code);
            }
        }
    }

    static RemoteViews buildViews(Context context) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_remote);
        views.setOnClickPendingIntent(R.id.widget_power, pending(context, 26));
        views.setOnClickPendingIntent(R.id.widget_home, pending(context, 3));
        views.setOnClickPendingIntent(R.id.widget_voldown, pending(context, 25));
        views.setOnClickPendingIntent(R.id.widget_volup, pending(context, 24));
        views.setOnClickPendingIntent(R.id.widget_title, openApp(context));
        return views;
    }

    private static PendingIntent pending(Context context, int keycode) {
        Intent i = new Intent(context, RemoteWidgetProvider.class);
        i.setAction(ACTION_KEY);
        i.putExtra("keycode", keycode);
        return PendingIntent.getBroadcast(context, keycode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent openApp(Context context) {
        Intent i = new Intent(context, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(context, 99, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
