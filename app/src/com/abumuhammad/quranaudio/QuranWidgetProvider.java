package com.abumuhammad.quranaudio;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.RemoteViews;

public class QuranWidgetProvider extends AppWidgetProvider {
    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        for (int id : ids) update(ctx, mgr, id);
    }

    public static void update(Context ctx, AppWidgetManager mgr, int id) {
        SharedPreferences p = ctx.getSharedPreferences("playback", Context.MODE_PRIVATE);
        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.widget_quran);
        v.setTextViewText(R.id.widget_title,
                p.getString("widgetTitle", "القرآن الكريم"));
        v.setTextViewText(R.id.widget_toggle, p.getBoolean("widgetPlaying", false) ? "❚❚" : "▶");
        v.setOnClickPendingIntent(R.id.widget_toggle, svc(ctx, PlaybackService.TOGGLE, 11));
        v.setOnClickPendingIntent(R.id.widget_next, svc(ctx, PlaybackService.NEXT, 12));
        v.setOnClickPendingIntent(R.id.widget_prev, svc(ctx, PlaybackService.PREV, 13));
        Intent open = new Intent(ctx, MainActivity.class);
        v.setOnClickPendingIntent(R.id.widget_title, PendingIntent.getActivity(
                ctx, 14, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        mgr.updateAppWidget(id, v);
    }

    private static PendingIntent svc(Context ctx, String action, int code) {
        Intent i = new Intent(ctx, PlaybackService.class).setAction(action);
        return PendingIntent.getService(ctx, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
