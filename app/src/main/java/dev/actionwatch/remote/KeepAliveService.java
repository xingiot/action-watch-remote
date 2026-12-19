// SPDX-License-Identifier: MIT
package dev.actionwatch.remote;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.*;

/** Lightweight foreground service to keep the BLE connection alive when the app moves to background. */
public final class KeepAliveService extends Service {
 private static final String CHANNEL="keep_alive";
 private static final String ALERT_CHANNEL="camera_alerts";
 private static final int NOTIFICATION_ID=1;
 public static final int ALERT_OVERHEAT=2,ALERT_STORAGE_FULL=3,ALERT_LONG_RUNNING=4;
 public static final String EXTRA_TITLE="title",EXTRA_FROM_NOTIFICATION="from_notification";

 public static void start(Context context,String title){
  try{
   Intent intent=new Intent(context,KeepAliveService.class);
   intent.putExtra(EXTRA_TITLE,title);
   context.startForegroundService(intent);
  }catch(RuntimeException ignored){}
 }

 public static void stop(Context context){
  try{context.stopService(new Intent(context,KeepAliveService.class));}catch(RuntimeException ignored){}
 }

 public static void notifyAlert(Context context,int id,String title,String text){
  try{
   NotificationManager nm=(NotificationManager)context.getSystemService(NOTIFICATION_SERVICE);
   if(nm==null)return;
   NotificationChannel ch=new NotificationChannel(ALERT_CHANNEL,"相机异常与时长提醒",NotificationManager.IMPORTANCE_HIGH);
   ch.enableVibration(true);
   nm.createNotificationChannel(ch);
   Intent open=new Intent(context,MainActivity.class);
   open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
   open.putExtra(EXTRA_FROM_NOTIFICATION,true);
   PendingIntent pi=PendingIntent.getActivity(context,id,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
   Notification n=new Notification.Builder(context,ALERT_CHANNEL)
    .setSmallIcon(R.drawable.ic_remote)
    .setContentTitle(title)
    .setContentText(text)
    .setAutoCancel(true)
    .setContentIntent(pi)
    .build();
   nm.notify(id,n);
  }catch(RuntimeException ignored){}
 }

 @Override public int onStartCommand(Intent intent,int flags,int startId){
  String title=intent==null?null:intent.getStringExtra(EXTRA_TITLE);
  if(title==null||title.isEmpty())title="Action 遥控后台保持中";
  NotificationManager nm=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
  if(nm!=null){
   NotificationChannel ch=new NotificationChannel(CHANNEL,"相机连接保持",NotificationManager.IMPORTANCE_LOW);
   ch.setShowBadge(false);
   nm.createNotificationChannel(ch);
  }
  Intent open=new Intent(this,MainActivity.class);
  open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
  open.putExtra(EXTRA_FROM_NOTIFICATION,true);
  PendingIntent pi=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
  Notification n=new Notification.Builder(this,CHANNEL)
   .setSmallIcon(R.drawable.ic_remote)
   .setContentTitle(title)
   .setContentText("点击返回遥控界面")
   .setOngoing(true)
   .setContentIntent(pi)
   .build();
  try{
   if(Build.VERSION.SDK_INT>=29)startForeground(NOTIFICATION_ID,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
   else startForeground(NOTIFICATION_ID,n);
  }catch(RuntimeException e){
   stopSelf();
  }
  return START_NOT_STICKY;
 }

 @Override public IBinder onBind(Intent intent){return null;}
}
