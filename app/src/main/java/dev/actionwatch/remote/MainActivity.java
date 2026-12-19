// SPDX-License-Identifier: MIT
package dev.actionwatch.remote;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.security.SecureRandom;
import java.util.*;

/** Watch BLE remote for DJI Osmo Action cameras with circular-first UI, pairing persistence, alerts, and GPS push. */
public class MainActivity extends Activity implements RemoteSession.Link {
 private static final UUID SERVICE=uuid("fff0"),NOTIFY=uuid("fff4"),WRITE=uuid("fff5"),CCCD=uuid("2902");
 private static UUID uuid(String s){return UUID.fromString("0000"+s+"-0000-1000-8000-00805f9b34fb");}
 private static final int BG=0xff000000,SURFACE=0xff1e1f22,SURFACE_PILL=0xff161719;
 private static final int AMBER=0xffffc86b,AMBER_TINT=0x29ffc86b,INK=0xff1f1400;
 private static final int RED=0xffff4d4f,ORANGE=0xffff9a3c,GREEN=0xff5ce69b,GREEN_TINT=0x295ce69b,ALERT=0xffff7066;
 private static final int TEXT=0xfff5f5f3,MUTED=0xff9ea0a6;
 private static final int DJI_MANUFACTURER_ID=0x08AA;
 private static final int[] PHOTO_DELAY_MS={500,1000,2000,3000,5000,10000};
 private static final long LONG_RUN_MS=8L*60*60*1000;

 private final Handler h=new Handler(Looper.getMainLooper());
 private final RemoteSession session=new RemoteSession(this);
 private ScanCallback scanCallback;
 private BluetoothAdapter adapter;private BluetoothLeScanner scanner;private BluetoothGatt gatt;private BluetoothGattCharacteristic tx;
 private final ArrayDeque<byte[]> writes=new ArrayDeque<>();private boolean writing,scanning,connecting;private int mtu=23;
 private long setupDeadline,writeDeadline;private int generation;

 // Home views
 private View connectedView,disconnectedView;
 private TextView statusDot,statusText,details,notice,discTitle,discStatus,recordLabel,delayText;
 private ImageView modeIcon,modeChevron,recordIcon,delayIcon,delayToggleIcon,gpsIcon;
 private View modeArea,record,delayButton,delayToggleButton,gpsIconButton,highlightButton,modeIconButton;
 private Button scan,gpsButton;
 private TextView gpsDetails;
 private LinearLayout root,devices;
 private String page="home";

 private String deviceName="Action 遥控";
 private final ArrayList<Button> modeChoices=new ArrayList<>();
 private AlertDialog activeDialog;
 private final DebugGate debugGate=new DebugGate();
 private GpsController gps;private final GpsData.Gate gpsGate=new GpsData.Gate();
 private SimulatedCamera fake;private boolean simulationGps,freezeSimulationGps;
 private GpsData.Fix fakeFix;private long nextFakeFix;private long gpsSent;
 private int gpsPermissionGeneration=-1;
 private final Set<String> seen=new HashSet<>();
 private boolean showAllDevices,keepAliveBg,quickLaunchShoot,photoDelayEnabled,overheatNotified,storageFullNotified,longRunNotified;
 private boolean foreground,screenOnFlag,swipeHandled;
 private float swipeDownX,swipeDownY;
 private int lastRecordKey=-1,lastDelayKey=-1,lastGpsKey=-1,lastModeIconKey=-1;
 private String pairedAddress,pairedName,pendingAddress;
 private int photoDelayMs;
 private long localCountdownEnd,appStartMs,lastShortcutMs;

 private long now(){return SystemClock.elapsedRealtime();}
 private boolean hasActiveLink(){return gatt!=null||fake!=null||connecting;}
 private void syncKeepAliveService(){if(keepAliveBg&&hasActiveLink())KeepAliveService.start(this,"已连接 "+deviceName);else KeepAliveService.stop(this);}
 private static String formatDelay(int ms){return ms==500?"0.5s":(ms/1000)+"s";}
 private long localCountdownRemainingMs(long t){return localCountdownEnd<=0?0:Math.max(0,localCountdownEnd-t);}
 private void cancelLocalCountdown(){localCountdownEnd=0;h.removeCallbacks(localShutter);}
 private boolean isStorageFull(){
  if(fake!=null||session.remainCapacityMb<0)return false;
  if(session.remainCapacityMb<=16)return true;
  return session.remainCapacityMb<512&&((session.photoMode()&&session.remainPhotos==0)||(session.videoMode()&&session.remainTimeSec==0));
 }
 @SuppressWarnings("deprecation")
 private void vibrate(boolean alert){
  try{
   Vibrator v=Build.VERSION.SDK_INT>=31?((VibratorManager)getSystemService(VIBRATOR_MANAGER_SERVICE)).getDefaultVibrator():(Vibrator)getSystemService(VIBRATOR_SERVICE);
   if(v==null||!v.hasVibrator())return;
   if(alert)v.vibrate(VibrationEffect.createWaveform(new long[]{0,40,60,40},-1));
   else v.vibrate(VibrationEffect.createOneShot(30,VibrationEffect.DEFAULT_AMPLITUDE));
  }catch(RuntimeException ignored){}
 }
 private void updateKeepScreenOn(boolean keep){
  if(keep==screenOnFlag)return;
  screenOnFlag=keep;
  if(keep)getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
 }

 private void checkAlerts(long t){
  if(!longRunNotified&&appStartMs>0&&t-appStartMs>=LONG_RUN_MS){
   longRunNotified=true;
   vibrate(true);
   KeepAliveService.notifyAlert(this,KeepAliveService.ALERT_LONG_RUNNING,"Action 遥控已运行 8 小时","应用长时间未关闭，如不再拍摄建议断开连接以节省电量");
  }
  if(fake!=null||!session.fresh(t))return;
  if(session.temperature>=2){
   if(!overheatNotified){overheatNotified=true;vibrate(true);KeepAliveService.notifyAlert(this,KeepAliveService.ALERT_OVERHEAT,"相机过热警告","相机温度过高，已暂停拍摄，请检查散热");}
  }else{overheatNotified=false;}
  if(isStorageFull()){
   if(!storageFullNotified){storageFullNotified=true;vibrate(true);KeepAliveService.notifyAlert(this,KeepAliveService.ALERT_STORAGE_FULL,"相机存储已满","存储空间不足，无法继续拍摄，请清理内存卡");}
  }else{storageFullNotified=false;}
 }

 private final Runnable longRunReminder=()->checkAlerts(now());
 private final Runnable localShutter=new Runnable(){public void run(){if(localCountdownEnd<=0)return;localCountdownEnd=0;if(session.photoMode()&&session.canRecord(now())){vibrate(false);session.toggle(now());}if(foreground)render();}};
 private final Runnable gpsTicker=new Runnable(){public void run(){pushGps();h.postDelayed(this,100);}};
 private final Runnable ticker=new Runnable(){public void run(){long t=now();if(fake!=null)for(byte[] b:fake.tick(t))session.receive(b,t);session.tick(t);checkAlerts(t);if(localCountdownEnd>0&&(!session.photoMode()||!session.canRecord(t)))cancelLocalCountdown();if(connecting&&t>setupDeadline)close("蓝牙连接/服务初始化超时");if(writing&&t>writeDeadline)close("蓝牙写入超时；结果未知，请查看相机");if(foreground)render();h.postDelayed(this,localCountdownEnd>0?150:500);}};

 @Override public void onCreate(Bundle b){
  super.onCreate(b);
  appStartMs=now();h.postDelayed(longRunReminder,LONG_RUN_MS);
  SharedPreferences sp=getSharedPreferences("settings",MODE_PRIVATE);
  keepAliveBg=sp.getBoolean("keep_alive_bg",true);
  quickLaunchShoot=sp.getBoolean("quick_launch_shoot",true);
  pairedAddress=sp.getString("paired_address",null);
  pairedName=sp.getString("paired_name",null);
  photoDelayMs=sp.getInt("photo_delay_ms",3000);
  photoDelayEnabled=sp.getBoolean("photo_delay_enabled",false);
  BluetoothManager manager=(BluetoothManager)getSystemService(BLUETOOTH_SERVICE);
  adapter=manager==null?null:manager.getAdapter();
  gps=new GpsController(this,()->{if(foreground)render();});
  if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
   requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},9);
  }
  showPage("home");
 }

 private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
 private TextView text(String value,int size){TextView v=new TextView(this);v.setText(value);v.setTextSize(size);v.setTextColor(TEXT);v.setFontFeatureSettings("tnum");return v;}
 private Drawable icon(int resource,int color,int size){Drawable d=getDrawable(resource).mutate();d.setTint(color);d.setBounds(0,0,dp(size),dp(size));return d;}
 private GradientDrawable shape(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
 private GradientDrawable amberOutlinedPill(){GradientDrawable d=shape(AMBER_TINT,21);d.setStroke(dp(1),AMBER);return d;}
 private Drawable ripple(Drawable base,int rippleColor){return new RippleDrawable(ColorStateList.valueOf(rippleColor),base,null);}
 private Button button(String value){
  Button b=new Button(this);b.setText(value);b.setAllCaps(false);b.setTextSize(14);b.setMinHeight(dp(44));b.setMinimumHeight(dp(44));b.setMinWidth(0);b.setMinimumWidth(0);
  b.setPadding(dp(14),dp(6),dp(14),dp(6));
  b.setTextColor(new ColorStateList(new int[][]{new int[]{android.R.attr.state_enabled},new int[]{}},new int[]{TEXT,0xff6e7075}));
  b.setBackground(ripple(shape(SURFACE,24),0x33ffffff));
  return b;
 }
 private Button menuButton(String value,int iconRes,int iconColor){
  Button b=button(value);
  b.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
  b.setCompoundDrawables(icon(iconRes,iconColor,18),null,null,null);
  b.setCompoundDrawablePadding(dp(10));
  b.setSingleLine(true);
  b.setEllipsize(TextUtils.TruncateAt.END);
  return b;
 }
 private FrameLayout circleIconButton(int iconRes,int iconColor,int bgColor,int sizeDp,String desc,ImageView[] outIcon){
  FrameLayout box=new FrameLayout(this);
  box.setClickable(true);box.setFocusable(true);box.setContentDescription(desc);
  box.setBackground(ripple(shape(bgColor,sizeDp/2),0x33ffffff));
  ImageView iv=new ImageView(this);
  iv.setImageDrawable(icon(iconRes,iconColor,20));
  FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(dp(20),dp(20),Gravity.CENTER);
  box.addView(iv,lp);
  if(outIcon!=null&&outIcon.length>0)outIcon[0]=iv;
  return box;
 }
 private void add(View v,int height,int top){
  LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,height<0?height:dp(height));
  lp.topMargin=dp(top);
  root.addView(v,lp);
 }

 private void showPage(String name){
  if(!name.equals("home")&&scanning){stopScan();seen.clear();session.message="扫描已暂停";}
  page=name;
  connectedView=null;disconnectedView=null;
  statusDot=null;statusText=null;details=null;notice=null;discTitle=null;discStatus=null;
  recordLabel=null;delayText=null;gpsDetails=null;
  modeIcon=null;modeChevron=null;recordIcon=null;delayIcon=null;delayToggleIcon=null;gpsIcon=null;
  modeArea=null;record=null;delayButton=null;delayToggleButton=null;gpsIconButton=null;highlightButton=null;modeIconButton=null;
  scan=null;gpsButton=null;devices=null;modeChoices.clear();
  lastRecordKey=-1;lastDelayKey=-1;lastGpsKey=-1;lastModeIconKey=-1;

  View content;
  if(name.equals("home")){
   content=buildHome();
  }else{
   ScrollView scroll=new ScrollView(this);
   scroll.setFillViewport(true);
   scroll.setBackgroundColor(BG);
   root=new LinearLayout(this);
   root.setOrientation(LinearLayout.VERTICAL);
   root.setGravity(Gravity.CENTER_HORIZONTAL);
   root.setPadding(dp(22),dp(18),dp(22),dp(42));
   scroll.addView(root);

   // Compact circular-safe header with Back icon + Title
   LinearLayout header=new LinearLayout(this);
   header.setOrientation(LinearLayout.HORIZONTAL);
   header.setGravity(Gravity.CENTER);
   FrameLayout back=circleIconButton(R.drawable.ic_arrow_back,TEXT,SURFACE,38,"返回",null);
   back.setOnClickListener(v->showPage(name.equals("about")||name.equals("debug")||name.equals("help")?"settings":"home"));
   header.addView(back,new LinearLayout.LayoutParams(dp(38),dp(38)));
   String heading=name.equals("settings")?"设置":name.equals("help")?"图标说明":name.equals("about")?"关于":name.equals("modes")?"选择模式":name.equals("gps")?"GPS 推送":"Debug";
   TextView title=text(heading,17);title.setTypeface(null,Typeface.BOLD);
   LinearLayout.LayoutParams tlp=new LinearLayout.LayoutParams(-2,-2);tlp.leftMargin=dp(10);
   header.addView(title,tlp);
   LinearLayout.LayoutParams hlp=new LinearLayout.LayoutParams(-2,-2);hlp.bottomMargin=dp(4);
   root.addView(header,hlp);

   if(name.equals("settings"))buildSettings();
   else if(name.equals("help"))buildHelp();
   else if(name.equals("about"))buildAbout();
   else if(name.equals("modes"))buildModes();
   else if(name.equals("gps"))buildGpsPage();
   else buildDebug();
   content=scroll;
  }
  content.setOnApplyWindowInsetsListener((v,insets)->{
   v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
   return insets;
  });
  setContentView(content);
  content.requestApplyInsets();
  render();
 }

 private View buildHome(){
  FrameLayout container=new FrameLayout(this);
  container.setBackgroundColor(BG);

  // 1) Connected / Connecting zero-scroll circular layout
  LinearLayout conn=new LinearLayout(this);
  conn.setOrientation(LinearLayout.VERTICAL);
  conn.setGravity(Gravity.CENTER_HORIZONTAL);
  conn.setPadding(dp(10),dp(14),dp(10),dp(12));

  // Top telemetry pill (centered inside top circular chord)
  LinearLayout pill=new LinearLayout(this);
  pill.setOrientation(LinearLayout.HORIZONTAL);
  pill.setGravity(Gravity.CENTER);
  pill.setBackground(shape(SURFACE_PILL,12));
  pill.setPadding(dp(10),dp(3),dp(10),dp(3));
  statusDot=text("●",9);statusDot.setTextColor(GREEN);
  pill.addView(statusDot);
  statusText=text("已连接",11);statusText.setSingleLine(true);statusText.setEllipsize(TextUtils.TruncateAt.END);
  LinearLayout.LayoutParams slp=new LinearLayout.LayoutParams(-2,-2);slp.leftMargin=dp(5);
  pill.addView(statusText,slp);
  conn.addView(pill,new LinearLayout.LayoutParams(-2,dp(24)));

  // Optional notice (only shown for pairing codes / errors)
  notice=text("",11);notice.setTextColor(AMBER);notice.setGravity(Gravity.CENTER);notice.setMaxLines(2);notice.setEllipsize(TextUtils.TruncateAt.END);notice.setVisibility(View.GONE);
  LinearLayout.LayoutParams nlp=new LinearLayout.LayoutParams(-2,-2);nlp.topMargin=dp(3);nlp.leftMargin=dp(18);nlp.rightMargin=dp(18);
  conn.addView(notice,nlp);

  // Center Mode / Recording timer hero
  LinearLayout modeBox=new LinearLayout(this);
  modeBox.setOrientation(LinearLayout.HORIZONTAL);
  modeBox.setGravity(Gravity.CENTER);
  modeBox.setClickable(true);modeBox.setFocusable(true);
  modeBox.setBackground(ripple(shape(Color.TRANSPARENT,22),0x22ffc86b));
  modeBox.setPadding(dp(12),dp(6),dp(10),dp(6));
  modeBox.setOnClickListener(v->chooseMode());
  modeIcon=new ImageView(this);
  modeBox.addView(modeIcon,new LinearLayout.LayoutParams(dp(20),dp(20)));
  details=text("拍照",21);details.setTypeface(null,Typeface.BOLD);details.setSingleLine(true);
  LinearLayout.LayoutParams dlp=new LinearLayout.LayoutParams(-2,-2);dlp.leftMargin=dp(6);
  modeBox.addView(details,dlp);
  modeChevron=new ImageView(this);
  modeChevron.setImageDrawable(icon(R.drawable.ic_chevron_right,AMBER,16));
  LinearLayout.LayoutParams clp=new LinearLayout.LayoutParams(dp(16),dp(16));clp.leftMargin=dp(2);
  modeBox.addView(modeChevron,clp);
  modeArea=modeBox;
  LinearLayout.LayoutParams mlp=new LinearLayout.LayoutParams(-2,dp(44));mlp.topMargin=dp(4);
  conn.addView(modeBox,mlp);

  // Middle Equator Action Row (icon-first, zero text clutter)
  LinearLayout actionRow=new LinearLayout(this);
  actionRow.setOrientation(LinearLayout.HORIZONTAL);
  actionRow.setGravity(Gravity.CENTER);

  // Photo delay duration pill [⏱ 3s]
  LinearLayout delayPill=new LinearLayout(this);
  delayPill.setOrientation(LinearLayout.HORIZONTAL);delayPill.setGravity(Gravity.CENTER);
  delayPill.setClickable(true);delayPill.setFocusable(true);delayPill.setContentDescription("切换延时档位");
  delayPill.setBackground(ripple(shape(SURFACE,21),0x33ffffff));
  delayPill.setPadding(dp(8),0,dp(8),0);
  delayIcon=new ImageView(this);
  delayPill.addView(delayIcon,new LinearLayout.LayoutParams(dp(15),dp(15)));
  delayText=text("3s",13);delayText.setTypeface(null,Typeface.BOLD);delayText.setSingleLine(true);
  LinearLayout.LayoutParams dtlp=new LinearLayout.LayoutParams(-2,-2);dtlp.leftMargin=dp(3);
  delayPill.addView(delayText,dtlp);
  delayPill.setOnClickListener(v->cyclePhotoDelay());
  delayButton=delayPill;
  LinearLayout.LayoutParams dbLp=new LinearLayout.LayoutParams(dp(60),dp(42));dbLp.rightMargin=dp(6);
  actionRow.addView(delayPill,dbLp);

  // Photo delay On/Off icon circle [⚡]
  ImageView[] dtOut=new ImageView[1];
  FrameLayout dtBtn=circleIconButton(R.drawable.ic_bolt,MUTED,SURFACE,42,"开关手表延时",dtOut);
  delayToggleIcon=dtOut[0];delayToggleButton=dtBtn;
  dtBtn.setOnClickListener(v->togglePhotoDelay());
  LinearLayout.LayoutParams dtBtnLp=new LinearLayout.LayoutParams(dp(42),dp(42));dtBtnLp.rightMargin=dp(6);
  actionRow.addView(dtBtn,dtBtnLp);

  // Video recording Highlight icon circle [★]
  FrameLayout hlBtn=circleIconButton(R.drawable.ic_star,AMBER,AMBER_TINT,44,"打高光标记",null);
  highlightButton=hlBtn;
  hlBtn.setOnClickListener(v->{if(session.sendHighlight(now())){vibrate(false);Toast.makeText(this,"已打高光标记",Toast.LENGTH_SHORT).show();}});
  LinearLayout.LayoutParams hlLp=new LinearLayout.LayoutParams(dp(44),dp(44));hlLp.rightMargin=dp(10);
  actionRow.addView(hlBtn,hlLp);

  // Video idle Mode switch icon circle [🎛]
  FrameLayout mtBtn=circleIconButton(R.drawable.ic_tune,AMBER,SURFACE,44,"切换拍摄模式",null);
  modeIconButton=mtBtn;
  mtBtn.setOnClickListener(v->chooseMode());
  LinearLayout.LayoutParams mtLp=new LinearLayout.LayoutParams(dp(44),dp(44));mtLp.rightMargin=dp(10);
  actionRow.addView(mtBtn,mtLp);

  // GPS status icon circle [📍]
  ImageView[] gpsOut=new ImageView[1];
  FrameLayout gpsBtn=circleIconButton(R.drawable.ic_location_on,MUTED,SURFACE,42,"GPS 推送设置",gpsOut);
  gpsIcon=gpsOut[0];gpsIconButton=gpsBtn;
  gpsBtn.setOnClickListener(v->showPage("gps"));
  LinearLayout.LayoutParams gLp=new LinearLayout.LayoutParams(dp(42),dp(42));gLp.rightMargin=dp(6);
  actionRow.addView(gpsBtn,gLp);

  // Settings icon circle [⚙]
  FrameLayout setBtn=circleIconButton(R.drawable.ic_settings,TEXT,SURFACE,42,"设置",null);
  setBtn.setOnClickListener(v->showPage("settings"));
  actionRow.addView(setBtn,new LinearLayout.LayoutParams(dp(42),dp(42)));

  LinearLayout.LayoutParams arLp=new LinearLayout.LayoutParams(-2,dp(46));arLp.topMargin=dp(8);
  conn.addView(actionRow,arLp);

  // Flexible spacer so shutter pill sits neatly in the bottom circular arc
  conn.addView(new View(this),new LinearLayout.LayoutParams(1,0,1));

  // Bottom Primary Shutter / Record Stadium Pill
  LinearLayout shutter=new LinearLayout(this);
  shutter.setOrientation(LinearLayout.HORIZONTAL);
  shutter.setGravity(Gravity.CENTER);
  shutter.setClickable(true);shutter.setFocusable(true);
  shutter.setBackground(ripple(shape(AMBER,29),0x26000000));
  recordIcon=new ImageView(this);
  shutter.addView(recordIcon,new LinearLayout.LayoutParams(dp(22),dp(22)));
  recordLabel=text("拍照",18);recordLabel.setTypeface(null,Typeface.BOLD);recordLabel.setTextColor(INK);
  LinearLayout.LayoutParams rllp=new LinearLayout.LayoutParams(-2,-2);rllp.leftMargin=dp(6);
  shutter.addView(recordLabel,rllp);
  shutter.setOnClickListener(v->onRecordClick());
  record=shutter;
  LinearLayout.LayoutParams rLp=new LinearLayout.LayoutParams(dp(152),dp(58));rLp.topMargin=dp(8);
  conn.addView(shutter,rLp);

  connectedView=conn;
  container.addView(conn,new FrameLayout.LayoutParams(-1,-1));

  // 2) Disconnected / Scanning round-padded scroll layout
  ScrollView discScroll=new ScrollView(this);
  discScroll.setFillViewport(true);
  discScroll.setBackgroundColor(BG);
  LinearLayout disc=new LinearLayout(this);
  disc.setOrientation(LinearLayout.VERTICAL);
  disc.setGravity(Gravity.CENTER_HORIZONTAL);
  disc.setPadding(dp(24),dp(24),dp(24),dp(32));
  discScroll.addView(disc);

  discTitle=text(deviceName,16);discTitle.setTypeface(null,Typeface.BOLD);discTitle.setSingleLine(true);discTitle.setEllipsize(TextUtils.TruncateAt.END);discTitle.setGravity(Gravity.CENTER);
  disc.addView(discTitle,new LinearLayout.LayoutParams(-2,-2));

  discStatus=text("未连接",12);discStatus.setTextColor(MUTED);discStatus.setGravity(Gravity.CENTER);
  LinearLayout.LayoutParams dslp=new LinearLayout.LayoutParams(-2,-2);dslp.topMargin=dp(4);
  disc.addView(discStatus,dslp);

  scan=button("连接相机");
  scan.setTextSize(16);scan.setTypeface(null,Typeface.BOLD);scan.setTextColor(INK);
  scan.setBackground(ripple(shape(AMBER,28),0x26000000));
  scan.setCompoundDrawables(icon(R.drawable.ic_bluetooth,INK,18),null,null,null);
  scan.setCompoundDrawablePadding(dp(4));
  scan.setOnClickListener(v->connectOrScan());
  LinearLayout.LayoutParams scanLp=new LinearLayout.LayoutParams(dp(156),dp(54));scanLp.topMargin=dp(16);
  disc.addView(scan,scanLp);

  devices=new LinearLayout(this);devices.setOrientation(LinearLayout.VERTICAL);devices.setGravity(Gravity.CENTER_HORIZONTAL);
  LinearLayout.LayoutParams devLp=new LinearLayout.LayoutParams(-1,-2);devLp.topMargin=dp(10);
  disc.addView(devices,devLp);

  FrameLayout discSet=circleIconButton(R.drawable.ic_settings,TEXT,SURFACE,42,"设置",null);
  discSet.setOnClickListener(v->showPage("settings"));
  LinearLayout.LayoutParams dsBtnLp=new LinearLayout.LayoutParams(dp(42),dp(42));dsBtnLp.topMargin=dp(16);
  disc.addView(discSet,dsBtnLp);

  disconnectedView=discScroll;
  container.addView(discScroll,new FrameLayout.LayoutParams(-1,-1));

  return container;
 }

 private void buildSettings(){
  boolean active=gatt!=null||fake!=null||connecting||scanning;
  Button connection=menuButton(active?"断开连接":pairedAddress!=null?"重连相机":"连接相机",R.drawable.ic_bluetooth,active?ALERT:AMBER);
  add(connection,48,10);
  connection.setOnClickListener(v->{if(active){close("已断开");showPage("home");}else{showPage("home");connectOrScan();}});

  addToggleRow(R.drawable.ic_shield,keepAliveBg,"后台保活：开","后台保活：关","切后台保持相机连接","切后台自动断开省电",on->{
   keepAliveBg=on;
   getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("keep_alive_bg",keepAliveBg).apply();
   syncKeepAliveService();
  });

  addToggleRow(R.drawable.ic_bolt,quickLaunchShoot,"快捷键拍照：开","快捷键拍照：关","按下键进程序并自动拍摄","按下键仅进程序，不拍摄",on->{
   quickLaunchShoot=on;
   getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("quick_launch_shoot",quickLaunchShoot).apply();
  });

  if(pairedAddress!=null){
   Button clear=menuButton("清除配对",R.drawable.ic_link_off,MUTED);
   add(clear,48,8);
   clear.setOnClickListener(v->confirmClearPairing());
  }

  Button help=menuButton("帮助（图标说明）",R.drawable.ic_help,AMBER);
  add(help,48,8);
  help.setOnClickListener(v->showPage("help"));

  Button about=menuButton("关于",R.drawable.ic_info,MUTED);
  add(about,48,8);
  about.setOnClickListener(v->showPage("about"));

  if(debugGate.enabled()){
   Button debug=menuButton("Debug",R.drawable.ic_tune,AMBER);
   add(debug,48,8);
   debug.setOnClickListener(v->showPage("debug"));
  }
 }

 private interface ToggleAction {void onToggle(boolean enabled);}
 private void addToggleRow(int iconRes,boolean initial,String onTitle,String offTitle,String onDesc,String offDesc,ToggleAction action){
  LinearLayout row=new LinearLayout(this);
  row.setOrientation(LinearLayout.HORIZONTAL);
  row.setGravity(Gravity.CENTER_VERTICAL);
  row.setClickable(true);row.setFocusable(true);
  row.setBackground(ripple(shape(SURFACE,22),0x33ffffff));
  row.setPadding(dp(12),dp(8),dp(12),dp(8));

  ImageView iv=new ImageView(this);
  row.addView(iv,new LinearLayout.LayoutParams(dp(18),dp(18)));

  LinearLayout col=new LinearLayout(this);
  col.setOrientation(LinearLayout.VERTICAL);
  TextView title=text("",14);title.setTypeface(null,Typeface.BOLD);title.setSingleLine(true);
  TextView sub=text("",11);sub.setTextColor(MUTED);sub.setSingleLine(true);sub.setEllipsize(TextUtils.TruncateAt.END);
  col.addView(title);col.addView(sub);
  LinearLayout.LayoutParams clp=new LinearLayout.LayoutParams(0,-2,1);clp.leftMargin=dp(10);
  row.addView(col,clp);

  final boolean[] state={initial};
  Runnable apply=()->{
   boolean on=state[0];
   iv.setImageDrawable(icon(iconRes,on?AMBER:MUTED,18));
   title.setText(on?onTitle:offTitle);
   sub.setText(on?onDesc:offDesc);
  };
  apply.run();
  row.setOnClickListener(v->{state[0]=!state[0];apply.run();action.onToggle(state[0]);});
  add(row,-2,8);
 }

 private void buildHelp(){
  addHelpItem(R.drawable.ic_camera,AMBER,SURFACE,"顶部模式 / 调参","点击模式名或调参图标，切换拍照、录像、慢动作等模式");
  addHelpItem(R.drawable.ic_timer,TEXT,SURFACE,"延时档位（拍照）","点击循环切换手表延时：0.5 / 1 / 2 / 3 / 5 / 10 秒");
  addHelpItem(R.drawable.ic_bolt,INK,AMBER,"延时开关（拍照）","琥珀色=开启手表延时，灰色=立即发送快门");
  addHelpItem(R.drawable.ic_star,AMBER,AMBER_TINT,"高光标记（录像）","录像中点击，给当前视频时间轴打黄色高光标记");
  addHelpItem(R.drawable.ic_location_on,GREEN,GREEN_TINT,"GPS 轨迹推送","灰=关闭，黄=定位中，绿=正常向相机推送定位与速度");
  addHelpItem(R.drawable.ic_radio_button_checked,INK,AMBER,"快门 / 停止按钮","琥珀=开始拍，红色=停止录像，橙色=点击取消倒计时");
  addHelpItem(R.drawable.ic_shield,GREEN,SURFACE,"顶部状态栏","绿点=已连接，红点=录像，橙红=过热/存储满；并显示电量与空间");
  addHelpItem(R.drawable.ic_settings,TEXT,SURFACE,"下键快捷键","手表下键设为启动本软件；设置中可切换「快捷键拍照」开/关");
 }

 private void addHelpItem(int iconRes,int iconColor,int badgeBg,String title,String desc){
  LinearLayout row=new LinearLayout(this);
  row.setOrientation(LinearLayout.HORIZONTAL);
  row.setGravity(Gravity.CENTER_VERTICAL);
  row.setBackground(shape(SURFACE,18));
  row.setPadding(dp(10),dp(8),dp(10),dp(8));

  FrameLayout badge=new FrameLayout(this);
  badge.setBackground(shape(badgeBg,17));
  ImageView iv=new ImageView(this);
  iv.setImageDrawable(icon(iconRes,iconColor,18));
  badge.addView(iv,new FrameLayout.LayoutParams(dp(18),dp(18),Gravity.CENTER));
  row.addView(badge,new LinearLayout.LayoutParams(dp(34),dp(34)));

  LinearLayout col=new LinearLayout(this);
  col.setOrientation(LinearLayout.VERTICAL);
  TextView t=text(title,13);t.setTypeface(null,Typeface.BOLD);
  TextView d=text(desc,11);d.setTextColor(MUTED);
  col.addView(t);col.addView(d);
  LinearLayout.LayoutParams clp=new LinearLayout.LayoutParams(0,-2,1);clp.leftMargin=dp(10);
  row.addView(col,clp);

  add(row,-2,8);
 }

 private void buildGpsPage(){
  gpsDetails=text("GPS已关闭",13);gpsDetails.setGravity(Gravity.CENTER);gpsDetails.setTextColor(MUTED);
  add(gpsDetails,-2,14);
  gpsButton=button("开启GPS");
  add(gpsButton,50,14);
  gpsButton.setOnClickListener(v->toggleGps());
 }

 private void confirmClearPairing(){
  String label=pairedName!=null?pairedName:pairedAddress;
  showDialog(new AlertDialog.Builder(this).setTitle("清除配对？").setMessage("将清除已保存的 "+label+"，之后可重新扫描连接其他相机。").setPositiveButton("清除",(d,w)->{
   pairedAddress=null;pairedName=null;pendingAddress=null;
   getSharedPreferences("settings",MODE_PRIVATE).edit().remove("paired_address").remove("paired_name").apply();
   if(gatt!=null||connecting)close("已清除配对");
   showPage("settings");
  }).setNegativeButton("取消",null));
 }

 private void buildAbout(){
  TextView app=text("Action 手表遥控",16);app.setTypeface(null,Typeface.BOLD);app.setGravity(Gravity.CENTER);add(app,-2,12);
  Button version=button("版本 0.4");add(version,48,10);version.setOnClickListener(v->{if(debugGate.tap(now())){Toast.makeText(this,"调试菜单已开启",Toast.LENGTH_SHORT).show();showPage("settings");}});
  TextView note=text("可在设置中开关后台保活与快捷即拍。彻底退出应用会断开连接并停止GPS。正在录制的视频请在相机上结束。",12);note.setTextColor(MUTED);note.setGravity(Gravity.CENTER);add(note,-2,12);
 }

 private void buildModes(){
  int[] values={1,0,2,5,10,40};
  for(int value:values){
   Button b=button(RemoteSession.modeName(value));
   b.setTag(value);modeChoices.add(b);add(b,48,8);
   b.setOnClickListener(v->{if(session.canSwitchMode(now())){session.switchMode(value,now());showPage("home");}});
  }
 }

 private void buildDebug(){
  Button connect=button(fake==null?"连接模拟设备":"退出模拟");connect.setEnabled(fake!=null||(gatt==null&&!scanning&&!connecting));add(connect,48,10);connect.setOnClickListener(v->{if(fake==null)startSimulation();else close("已断开");showPage("home");});
  if(fake!=null){Button faults=button("模拟测试");add(faults,46,8);faults.setOnClickListener(v->simulationOptions());}
  gpsDetails=text("",12);gpsDetails.setGravity(Gravity.CENTER);gpsDetails.setTextColor(MUTED);add(gpsDetails,-2,10);
  Button disable=button("关闭Debug");add(disable,46,10);disable.setOnClickListener(v->{debugGate.disable();if(fake!=null)close("已断开");showPage("settings");});
 }

 private boolean permissions(){if(Build.VERSION.SDK_INT>=31)return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)==PackageManager.PERMISSION_GRANTED&&checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED;return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED;}
 private void connectOrScan(){
  if(pairedAddress==null){requestScan(false);return;}
  if(!page.equals("home"))showPage("home");
  if(!permissions()){requestPermissions(Build.VERSION.SDK_INT>=31?new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT}:new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},7);return;}
  try{
   if(adapter==null){session.message="设备不支持蓝牙";render();return;}
   if(!adapter.isEnabled()){session.message="请在手表设置开启蓝牙";render();return;}
   connect(adapter.getRemoteDevice(pairedAddress),pairedName);
  }catch(IllegalArgumentException e){pairedAddress=null;pairedName=null;requestScan(false);}
 }
 private void requestScan(boolean allDevices){
  if(!page.equals("home"))showPage("home");
  if(!permissions()){requestPermissions(Build.VERSION.SDK_INT>=31?new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT}:new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},7);return;}
  try{if(adapter==null){session.message="设备不支持蓝牙";render();return;}if(!adapter.isEnabled()){session.message="请在手表设置开启蓝牙";render();return;}
   close("扫描中…");if(devices!=null)devices.removeAllViews();seen.clear();showAllDevices=allDevices;scanner=adapter.getBluetoothLeScanner();if(scanner==null){close("蓝牙扫描不可用");return;}
   scanning=true;if(scan!=null)scan.setEnabled(false);scanCallback=newScanCallback(generation);scanner.startScan(null,new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),scanCallback);
   int token=generation;h.postDelayed(()->{if(token!=generation||!scanning)return;stopScan();
    if(seen.isEmpty()){
     session.message=showAllDevices?"未发现设备：检查相机蓝牙、定位和权限":"未发现相机，可重试或扫描全部";
     if(!showAllDevices&&devices!=null){Button all=button("扫描全部 BLE 设备");all.setOnClickListener(v->requestScan(true));LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(44));lp.topMargin=dp(6);devices.addView(all,lp);}
    }else{session.message="扫描结束，请选择相机";}
    render();},12000);
  }catch(SecurityException e){close("缺少蓝牙/定位权限，请在设置允许");}catch(RuntimeException e){close("扫描失败："+e.getClass().getSimpleName());}
 }
 private static boolean isCameraCandidate(String name,ScanRecord record){
  if(name!=null){String n=name.toLowerCase(Locale.ROOT);if(n.contains("osmo")||n.contains("action")||n.contains("dji"))return true;}
  return record!=null&&record.getManufacturerSpecificData(DJI_MANUFACTURER_ID)!=null;
 }
 @Override public void onRequestPermissionsResult(int code,String[] ps,int[] results){super.onRequestPermissionsResult(code,ps,results);if(code==8){if(gpsPermissionGeneration==generation&&fake==null&&session.fresh(now())){if(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED)gps.start();else gps.message="未获精确定位，GPS保持关闭";}gpsPermissionGeneration=-1;render();return;}if(code==7){if(permissions()){if(page.equals("home"))connectOrScan();else{session.message="权限已允许，请连接相机";render();}}else{session.message="权限未允许；可再次扫描或在设置中授权";render();}}}
 private ScanCallback newScanCallback(final int token){return new ScanCallback(){
  @Override public void onScanResult(int callbackType,ScanResult r){h.post(()->{
   if(!scanning||token!=generation)return;
   try{BluetoothDevice d=r.getDevice();String address=d.getAddress();if(seen.contains(address)||seen.size()>=30)return;
    ScanRecord record=r.getScanRecord();
    String name=record==null?null:record.getDeviceName();if(name==null)name=d.getName();
    if(!showAllDevices&&!isCameraCandidate(name,record))return;
    final String displayName=name!=null?name:"未命名 BLE 设备";seen.add(address);
    if(devices!=null){
     Button b=button(displayName+"\n"+r.getRssi()+" dBm");
     b.setTextSize(13);
     b.setOnClickListener(v->connect(d,displayName));
     LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.topMargin=dp(6);
     devices.addView(b,lp);
    }
   }catch(SecurityException e){close("蓝牙权限已撤回");}
  });}
  @Override public void onScanFailed(int errorCode){h.post(()->{if(scanning&&token==generation)close("扫描失败，代码 "+errorCode+"；稍候重试");});}
 };}
 private void stopScan(){if(scanning&&scanner!=null){try{scanner.stopScan(scanCallback);}catch(SecurityException ignored){}}scanning=false;}
 private void connect(BluetoothDevice d,String preferredName){
  close("正在连接…");if(devices!=null)devices.removeAllViews();connecting=true;setupDeadline=now()+18000;pendingAddress=d.getAddress();
  try{String n=preferredName!=null&&!preferredName.isEmpty()&&!preferredName.equals("未命名 BLE 设备")?preferredName:d.getName();deviceName=n==null?"Action 相机":n;gatt=d.connectGatt(this,false,callback,BluetoothDevice.TRANSPORT_LE);if(gatt==null)close("无法创建蓝牙连接");else syncKeepAliveService();}catch(SecurityException e){close("蓝牙权限不足");}render();
 }
 private boolean current(BluetoothGatt g){return g==gatt;}
 private final BluetoothGattCallback callback=new BluetoothGattCallback(){
  @Override public void onConnectionStateChange(BluetoothGatt g,int code,int state){h.post(()->{if(!current(g)){try{g.close();}catch(SecurityException ignored){}return;}if(code!=BluetoothGatt.GATT_SUCCESS||state==BluetoothProfile.STATE_DISCONNECTED){close("连接已断开 ("+code+")");return;}if(state==BluetoothProfile.STATE_CONNECTED){try{session.message="发现相机服务…";if(!g.discoverServices())close("服务发现未启动");}catch(SecurityException e){close("蓝牙权限不足");}}});}
  @Override public void onServicesDiscovered(BluetoothGatt g,int code){h.post(()->{if(!current(g))return;try{
   BluetoothGattService s=g.getService(SERVICE);BluetoothGattCharacteristic rx=s==null?null:s.getCharacteristic(NOTIFY);tx=s==null?null:s.getCharacteristic(WRITE);
   if(code!=0||rx==null||tx==null||(rx.getProperties()&BluetoothGattCharacteristic.PROPERTY_NOTIFY)==0||(tx.getProperties()&BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)==0){close("设备没有预期的 DJI BLE 服务");return;}
   if(!g.setCharacteristicNotification(rx,true)){close("无法启用相机通知");return;}
   BluetoothGattDescriptor d=rx.getDescriptor(CCCD);if(d==null){close("缺少通知描述符");return;}d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);if(!g.writeDescriptor(d))close("通知订阅未启动");
  }catch(SecurityException e){close("蓝牙权限不足");}});}
  @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int code){h.post(()->{if(!current(g))return;if(code!=0){close("通知订阅失败："+code);return;}try{if(!g.requestMtu(185))beginPairing();}catch(SecurityException e){close("蓝牙权限不足");}});}
  @Override public void onMtuChanged(BluetoothGatt g,int size,int code){h.post(()->{if(!current(g))return;if(code==0)mtu=Math.max(23,size);beginPairing();});}
  @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){byte[] value=c.getValue();if(value!=null)accept(g,c.getUuid(),value.clone());}
  @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value){accept(g,c.getUuid(),value.clone());}
  private void accept(BluetoothGatt g,UUID id,byte[] b){h.post(()->{if(current(g)&&NOTIFY.equals(id))session.receive(b,now());});}
  @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int code){h.post(()->{if(!current(g)||!writing)return;writing=false;if(code!=0){close("BLE写入失败："+code+"；请查看相机");return;}pump();});}
 };
 private void beginPairing(){if(!connecting)return;connecting=false;
  SharedPreferences prefs=getSharedPreferences("identity",MODE_PRIVATE);String saved=prefs.getString("id",null);byte[] identity=new byte[10];SecureRandom random=new SecureRandom();
  if(saved==null){random.nextBytes(identity);identity[4]=(byte)((identity[4]|2)&254);StringBuilder s=new StringBuilder();for(byte b:identity)s.append(String.format(Locale.ROOT,"%02x",b&255));prefs.edit().putString("id",s.toString()).apply();}else{for(int i=0;i<identity.length;i++)identity[i]=(byte)Integer.parseInt(saved.substring(i*2,i*2+2),16);}
  boolean requireVerify=pairedAddress==null||!pairedAddress.equals(pendingAddress);
  session.start(identity,random.nextInt(10000),requireVerify,now());
 }
 @Override public void send(byte[] bytes){if(fake!=null){SimulatedCamera peer=fake;int token=generation;List<byte[]> reply=peer.accept(bytes,now());h.post(()->{if(token==generation&&fake==peer)for(byte[] b:reply)session.receive(b,now());});return;}if(gatt==null||tx==null){close("蓝牙未就绪");return;}int size=Math.max(20,mtu-3);for(int i=0;i<bytes.length;i+=size)writes.add(Arrays.copyOfRange(bytes,i,Math.min(bytes.length,i+size)));pump();}
 private void pump(){if(writing||writes.isEmpty()||gatt==null||tx==null)return;byte[] data=writes.remove();tx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);tx.setValue(data);writing=true;writeDeadline=now()+3500;try{if(!gatt.writeCharacteristic(tx))close("BLE写入未被接受；请查看相机");}catch(SecurityException e){close("蓝牙权限已撤回");}}
 @Override public void close(String reason){if(activeDialog!=null)activeDialog.dismiss();generation++;cancelLocalCountdown();overheatNotified=false;storageFullNotified=false;gpsGate.reset();gpsPermissionGeneration=-1;if(gps!=null)gps.stop();fake=null;simulationGps=false;freezeSimulationGps=false;fakeFix=null;gpsSent=0;stopScan();connecting=false;writing=false;writes.clear();mtu=23;tx=null;pendingAddress=null;BluetoothGatt old=gatt;gatt=null;if(old!=null){try{old.disconnect();}catch(SecurityException ignored){}try{old.close();}catch(SecurityException ignored){}}KeepAliveService.stop(this);session.reset();deviceName="Action 遥控";session.message=reason;render();}
 @Override public void changed(){
  if(gatt!=null&&fake==null&&pendingAddress!=null&&session.stage==RemoteSession.Stage.READY){
   pairedAddress=pendingAddress;pairedName=deviceName;pendingAddress=null;
   getSharedPreferences("settings",MODE_PRIVATE).edit().putString("paired_address",pairedAddress).putString("paired_name",pairedName).apply();
   vibrate(false);
  }
  checkAlerts(now());
  if(foreground)render();
 }

 private void render(){
  long t=now();
  boolean hasTransport=gatt!=null||fake!=null||connecting;
  boolean gpsOn=simulationGps||(gps!=null&&gps.active());
  GpsData.Fix f=fake!=null?fakeFix:gps==null?null:gps.fix();
  boolean valid=GpsData.invalidReason(f,t)==null;
  String gpsState=gpsOn?(valid?"定位正常":"正在定位"):(gps==null?"已关闭":gps.message);

  if(connectedView!=null)connectedView.setVisibility(hasTransport?View.VISIBLE:View.GONE);
  if(disconnectedView!=null)disconnectedView.setVisibility(hasTransport?View.GONE:View.VISIBLE);

  // Disconnected Home state
  if(discTitle!=null)discTitle.setText(pairedName!=null?pairedName:deviceName);
  if(discStatus!=null){discStatus.setText(session.message);discStatus.setTextColor(scanning?AMBER:MUTED);}
  if(scan!=null){scan.setEnabled(!scanning);scan.setAlpha(scanning?0.6f:1f);scan.setText(scanning?"扫描中…":pairedAddress!=null?"重连相机":"连接相机");}

  // Connected Home state
  if(statusText!=null){
   boolean fresh=session.fresh(t);
   boolean full=fresh&&isStorageFull();
   boolean hot=fresh&&session.temperature>=2;
   boolean sleeping=fresh&&session.powerMode==3;
   boolean rec=session.recording();

   int dotColor=(hot||full)?ALERT:rec?RED:(fake!=null||sleeping)?AMBER:fresh?GREEN:MUTED;
   statusDot.setTextColor(dotColor);

   String label;
   if(fresh&&session.battery>=0){
    StringBuilder sb=new StringBuilder();
    if(fake!=null)sb.append("模拟 · ");
    if(hot)sb.append("过热 · ");
    else if(full)sb.append("存储满 · ");
    else if(sleeping)sb.append("休眠 · ");
    sb.append(session.battery).append("%");
    if(session.remainCapacityMb>=0){
     sb.append(" · ").append(session.remainCapacityMb>=1024?String.format(Locale.ROOT,"%.0fG",session.remainCapacityMb/1024.0):session.remainCapacityMb+"M");
    }
    label=sb.toString();
   }else{
    label=session.message.length()>10?(hasTransport?"连接中…":"未连接"):session.message;
   }
   statusText.setText(label);
   statusText.setTextColor((hot||full)?ALERT:TEXT);

   boolean showNotice=session.message.length()>8;
   notice.setVisibility(showNotice?View.VISIBLE:View.GONE);
   notice.setText(showNotice?session.message:"");
  }

  long localRemMs=localCountdownRemainingMs(t);
  boolean localCounting=localRemMs>0;
  updateKeepScreenOn(scanning||connecting||localCounting||session.recording()||session.photoCountdown>0);

  if(details!=null){
   boolean rec=session.recording();
   boolean sleeping=session.powerMode==3;
   int modeIconKey=rec?1:sleeping?2:(session.photoMode()?3:4);
   if(rec){
    details.setText(String.format(Locale.ROOT,"%02d:%02d",session.seconds/60,session.seconds%60));
    details.setTextColor(RED);
    modeChevron.setVisibility(View.GONE);
   }else{
    details.setText(sleeping?"已休眠":RemoteSession.modeName(session.mode));
    details.setTextColor(sleeping?AMBER:TEXT);
    modeChevron.setVisibility(session.canSwitchMode(t)&&!localCounting?View.VISIBLE:View.GONE);
   }
   if(modeIconKey!=lastModeIconKey){
    lastModeIconKey=modeIconKey;
    if(rec)modeIcon.setImageDrawable(icon(R.drawable.ic_radio_button_checked,RED,16));
    else modeIcon.setImageDrawable(icon(session.photoMode()?R.drawable.ic_camera:R.drawable.ic_videocam,sleeping?MUTED:AMBER,20));
   }
   modeArea.setEnabled(!localCounting&&session.canSwitchMode(t));
   modeArea.setAlpha((rec||modeArea.isEnabled()||sleeping)?1f:0.6f);
  }

  // Equator icon toolbar (cached backgrounds to preserve ripples and avoid GC churn)
  boolean inPhoto=session.photoMode();
  boolean rec=session.recording();
  boolean canEdit=localRemMs==0&&session.canRecord(t);

  if(delayButton!=null){
   delayButton.setVisibility(inPhoto&&session.powerMode!=3?View.VISIBLE:View.GONE);
   delayButton.setEnabled(canEdit);
   delayButton.setAlpha(canEdit?1f:0.45f);
   delayText.setText(formatDelay(photoDelayMs));
   delayText.setTextColor(photoDelayEnabled?AMBER:TEXT);
   int delayKey=photoDelayEnabled?1:0;
   if(delayKey!=lastDelayKey){
    lastDelayKey=delayKey;
    delayIcon.setImageDrawable(icon(R.drawable.ic_timer,photoDelayEnabled?AMBER:MUTED,15));
    delayButton.setBackground(ripple(photoDelayEnabled?amberOutlinedPill():shape(SURFACE,21),0x33ffffff));
    if(delayToggleButton!=null){
     delayToggleIcon.setImageDrawable(icon(R.drawable.ic_bolt,photoDelayEnabled?INK:MUTED,20));
     delayToggleButton.setBackground(ripple(shape(photoDelayEnabled?AMBER:SURFACE,21),0x33ffffff));
    }
   }
  }
  if(delayToggleButton!=null){
   delayToggleButton.setVisibility(inPhoto&&session.powerMode!=3?View.VISIBLE:View.GONE);
   delayToggleButton.setEnabled(canEdit);
   delayToggleButton.setAlpha(canEdit?1f:0.45f);
  }
  if(highlightButton!=null){
   highlightButton.setVisibility(!inPhoto&&rec?View.VISIBLE:View.GONE);
   highlightButton.setEnabled(session.canHighlight(t));
   highlightButton.setAlpha(highlightButton.isEnabled()?1f:0.45f);
  }
  if(modeIconButton!=null){
   modeIconButton.setVisibility(!inPhoto&&!rec?View.VISIBLE:View.GONE);
   modeIconButton.setEnabled(!localCounting&&session.canSwitchMode(t));
   modeIconButton.setAlpha(modeIconButton.isEnabled()?1f:0.45f);
  }
  if(gpsIconButton!=null){
   int gpsKey=gpsOn?(valid?2:1):0;
   if(gpsKey!=lastGpsKey){
    lastGpsKey=gpsKey;
    int gColor=gpsKey==2?GREEN:gpsKey==1?AMBER:MUTED;
    int gBg=gpsKey==2?GREEN_TINT:gpsKey==1?AMBER_TINT:SURFACE;
    gpsIcon.setImageDrawable(icon(R.drawable.ic_location_on,gColor,20));
    gpsIconButton.setBackground(ripple(shape(gBg,21),0x33ffffff));
   }
  }

  // Primary Shutter / Record pill
  if(record!=null){
   boolean enabled=localCounting||session.canRecord(t);
   record.setEnabled(enabled);
   record.setAlpha(enabled?1f:0.45f);
   int recordKey,bgColor,fgColor,icRes;
   String label;
   if(localCounting){
    String remLabel=photoDelayMs==500?"0.5s":((localRemMs+999)/1000)+"s";
    recordKey=1;bgColor=ORANGE;fgColor=INK;icRes=R.drawable.ic_close;label="取消 "+remLabel;
   }else if(inPhoto){
    recordKey=2;bgColor=AMBER;fgColor=INK;icRes=R.drawable.ic_camera;
    if(session.photoCountdown>0)label=session.photoCountdown+"s";
    else label=(session.pendingRecord||session.cameraStatus==3)?"拍摄中…":"拍照";
   }else{
    recordKey=rec?3:4;bgColor=rec?RED:AMBER;fgColor=rec?TEXT:INK;icRes=rec?R.drawable.ic_stop:R.drawable.ic_radio_button_checked;
    label=session.pendingRecord?(rec?"停止中…":"开始中…"):rec?"停止":"录像";
   }
   if(recordKey!=lastRecordKey){
    lastRecordKey=recordKey;
    record.setBackground(ripple(shape(bgColor,29),rec?0x33ffffff:0x26000000));
    recordIcon.setImageDrawable(icon(icRes,fgColor,22));
    recordLabel.setTextColor(fgColor);
   }
   recordLabel.setText(label);
  }

  // Sub-pages
  if(gpsButton!=null){
   gpsButton.setEnabled(gpsOn||session.fresh(t));
   gpsButton.setText(gpsOn?"关闭 GPS":fake!=null?"开启模拟 GPS":"开启 GPS");
  }
  if(gpsDetails!=null){
   if(page.equals("debug"))gpsDetails.setText(String.format(Locale.CHINA,"采样 %.1f Hz\n发送上限 10 Hz\n已发送 %d 帧",fake!=null?1.0:gps.sampleHz,gpsSent));
   else gpsDetails.setText((fake!=null?"模拟GPS · ":"")+(fake==null&&gpsOn&&!valid?(f!=null?"定位已过期，等待更新":gps.message):gpsState));
  }
  for(Button b:modeChoices){
   int mode=(Integer)b.getTag();
   b.setEnabled(session.canSwitchMode(t));
   b.setText(RemoteSession.modeName(mode)+(session.mode==mode?" · 当前":""));
   b.setTextColor(session.mode==mode?AMBER:TEXT);
  }
 }

 private void cyclePhotoDelay(){
  if(localCountdownEnd>0||!session.canRecord(now()))return;
  int idx=0;for(int i=0;i<PHOTO_DELAY_MS.length;i++)if(PHOTO_DELAY_MS[i]==photoDelayMs){idx=i;break;}
  photoDelayMs=PHOTO_DELAY_MS[(idx+1)%PHOTO_DELAY_MS.length];
  getSharedPreferences("settings",MODE_PRIVATE).edit().putInt("photo_delay_ms",photoDelayMs).apply();
  render();
 }
 private void togglePhotoDelay(){
  if(localCountdownEnd>0||!session.canRecord(now()))return;
  photoDelayEnabled=!photoDelayEnabled;
  getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("photo_delay_enabled",photoDelayEnabled).apply();
  render();
 }
 private void onRecordClick(){
  if(localCountdownEnd>0){vibrate(false);cancelLocalCountdown();render();return;}
  long t=now();
  if(!session.canRecord(t))return;
  vibrate(false);
  if(session.photoMode()&&photoDelayEnabled&&photoDelayMs>0){
   localCountdownEnd=t+photoDelayMs;
   h.removeCallbacks(localShutter);h.postDelayed(localShutter,photoDelayMs);
   h.removeCallbacks(ticker);h.post(ticker);
   render();
  }else{
   session.toggle(t);
  }
 }
 private void showDialog(AlertDialog.Builder builder){if(activeDialog!=null)activeDialog.dismiss();activeDialog=builder.create();activeDialog.setOnDismissListener(d->{if(activeDialog==d)activeDialog=null;});activeDialog.show();}
 private void chooseMode(){if(localCountdownEnd==0&&session.canSwitchMode(now()))showPage("modes");}
 private void toggleGps(){
  if(simulationGps||(gps!=null&&gps.active())){simulationGps=false;fakeFix=null;gpsGate.reset();gps.stop();render();return;}
  if(!session.fresh(now()))return;
  if(fake!=null){gpsGate.reset();simulationGps=true;freezeSimulationGps=false;nextFakeFix=0;render();return;}
  int token=generation;
  showDialog(new AlertDialog.Builder(this).setTitle("开启GPS推送？").setMessage("将手表位置、速度和高度发给当前相机。退出应用或断开时停止。").setPositiveButton("开启",(d,w)->{
   if(token!=generation||fake!=null||!session.fresh(now()))return;
   if(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){gpsPermissionGeneration=generation;requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},8);}else gps.start();
  }).setNegativeButton("取消",null));
 }
 private void pushGps(){
  long t=now();
  if(fake!=null&&simulationGps&&!freezeSimulationGps&&t>=nextFakeFix){nextFakeFix=t+1000;fakeFix=new GpsData.Fix(System.currentTimeMillis(),t,116.391,39.907,50,1,0,0,3,4,0.5,12);}
  boolean on=fake!=null?simulationGps:gps!=null&&gps.active();if(!on)return;
  if(fake==null&&session.powerMode==3){gps.stop();gps.message="相机休眠，GPS推送已停止";if(foreground)render();return;}
  if(fake==null&&checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){gps.stop();gps.message="定位权限已撤回，推送停止";if(foreground)render();return;}
  GpsData.Fix f=fake!=null?fakeFix:gps.fix();
  boolean linkReady=(fake!=null||(!writing&&writes.isEmpty()&&gatt!=null))&&!session.pendingRecord&&!session.pendingMode;
  byte[] payload=gpsGate.poll(f,t,session.fresh(t),linkReady);
  if(payload!=null&&session.sendGps(payload,t))gpsSent++;
 }
 private void startSimulation(){
  if(!debugGate.enabled()||fake!=null||gatt!=null||scanning||connecting)return;
  close("启动本机模拟");deviceName="Action 5 Pro";fake=new SimulatedCamera();session.start(new byte[10],1234,now());render();
 }
 private void simulationOptions(){
  if(!debugGate.enabled()||fake==null)return;final SimulatedCamera peer=fake;
  String[] options={"恢复正常响应","下条指令：拒绝","下条指令：仅应答","下条指令：丢包","下条指令：错序应答","暂停/恢复状态","暂停/恢复GPS","模拟断连"};
  showDialog(new AlertDialog.Builder(this).setTitle("模拟测试").setItems(options,(d,index)->{if(fake!=peer)return;if(index<5)peer.nextFault=SimulatedCamera.Fault.values()[index];else if(index==5)peer.sendStatus=!peer.sendStatus;else if(index==6)freezeSimulationGps=!freezeSimulationGps;else close("模拟设备已断开");render();}).setNegativeButton("取消",null));
 }
 @Override protected void onNewIntent(Intent intent){
  super.onNewIntent(intent);
  setIntent(intent);
  if(!quickLaunchShoot||intent==null||intent.getBooleanExtra(KeepAliveService.EXTRA_FROM_NOTIFICATION,false))return;
  long t=now();
  if(t-lastShortcutMs<400)return;
  lastShortcutMs=t;
  if(!page.equals("home"))showPage("home");
  if(localCountdownEnd>0||session.canRecord(t))onRecordClick();
 }
 @Override public boolean dispatchTouchEvent(MotionEvent ev){
  int action=ev.getActionMasked();
  if(swipeHandled){
   if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL)swipeHandled=false;
   return true;
  }
  if(!page.equals("home")){
   if(action==MotionEvent.ACTION_DOWN){
    swipeDownX=ev.getX();swipeDownY=ev.getY();
   }else if(action==MotionEvent.ACTION_MOVE){
    float dx=ev.getX()-swipeDownX,dy=ev.getY()-swipeDownY;
    if(Math.abs(dx)>dp(48)&&Math.abs(dx)>Math.abs(dy)*1.5f){
     swipeHandled=true;
     MotionEvent cancel=MotionEvent.obtain(ev);
     cancel.setAction(MotionEvent.ACTION_CANCEL);
     super.dispatchTouchEvent(cancel);
     cancel.recycle();
     vibrate(false);
     onBackPressed();
     return true;
    }
   }
  }
  return super.dispatchTouchEvent(ev);
 }
 @Override protected void onStart(){super.onStart();foreground=true;h.removeCallbacks(ticker);h.removeCallbacks(gpsTicker);h.post(ticker);h.post(gpsTicker);render();}
 @Override protected void onStop(){super.onStop();foreground=false;updateKeepScreenOn(false);if(keepAliveBg&&hasActiveLink()){stopScan();syncKeepAliveService();}else{h.removeCallbacks(ticker);h.removeCallbacks(gpsTicker);debugGate.disable();close(hasActiveLink()?"已断开，请重新连接":"未连接");showPage("home");}}
 @Override public void onBackPressed(){if(!page.equals("home"))showPage(page.equals("about")||page.equals("debug")||page.equals("help")?"settings":"home");else super.onBackPressed();}
 @Override protected void onDestroy(){KeepAliveService.stop(this);close("已断开");h.removeCallbacksAndMessages(null);super.onDestroy();}
}
