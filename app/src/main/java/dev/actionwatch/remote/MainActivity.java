// SPDX-License-Identifier: MIT
package dev.actionwatch.remote;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.*;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.security.SecureRandom;
import java.util.*;

/** Foreground-only BLE remote, no accounts, Internet permission, service, or automatic recording. */
public class MainActivity extends Activity implements RemoteSession.Link {
 private static final UUID SERVICE=uuid("fff0"),NOTIFY=uuid("fff4"),WRITE=uuid("fff5"),CCCD=uuid("2902");
 private static UUID uuid(String s){return UUID.fromString("0000"+s+"-0000-1000-8000-00805f9b34fb");}
 private final Handler h=new Handler(Looper.getMainLooper());
 private final RemoteSession session=new RemoteSession(this);
 private ScanCallback scanCallback;
 private BluetoothAdapter adapter;private BluetoothLeScanner scanner;private BluetoothGatt gatt;private BluetoothGattCharacteristic tx;
 private final ArrayDeque<byte[]> writes=new ArrayDeque<>();private boolean writing,scanning,connecting;private int mtu=23;
 private long setupDeadline,writeDeadline;private int generation;
 private TextView status,details,gpsDetails,cameraTitle,notice;
 private Button scan,record,gpsButton,delayButton,delayToggleButton,highlightButton;private TextView modeButton;private LinearLayout modeArea,delayRow;
 private LinearLayout root,recordDock;private ScrollView scroll;private String page="home";
 private static final int AMBER=0xffffca7a,INK=0xff261800,SURFACE=0xff20201d,MUTED=0xffbbb8b2;
 private String deviceName="Action 遥控";
 private final ArrayList<Button> modeChoices=new ArrayList<>();
 private AlertDialog activeDialog;
 private final DebugGate debugGate=new DebugGate();
 private GpsController gps;private final GpsData.Gate gpsGate=new GpsData.Gate();
 private SimulatedCamera fake;private boolean simulationGps,freezeSimulationGps;
 private GpsData.Fix fakeFix;private long nextFakeFix;private long gpsSent;
 private int gpsPermissionGeneration=-1;private LinearLayout devices;
 private static final int DJI_MANUFACTURER_ID=0x08AA;
 private static final int[] PHOTO_DELAY_MS={500,1000,2000,3000,5000,10000};
 private static final long LONG_RUN_MS=8L*60*60*1000;
 private final Set<String> seen=new HashSet<>();
 private boolean showAllDevices,keepAliveBg,quickLaunchShoot,photoDelayEnabled,overheatNotified,storageFullNotified,longRunNotified;
 private String pairedAddress,pairedName,pendingAddress;
 private int photoDelayMs;
 private long localCountdownEnd,appStartMs,lastShortcutMs;
 private long now(){return SystemClock.elapsedRealtime();}
 private boolean hasActiveLink(){return gatt!=null||fake!=null||connecting;}
 private void syncKeepAliveService(){if(keepAliveBg&&hasActiveLink())KeepAliveService.start(this,"已连接 "+deviceName);else KeepAliveService.stop(this);}
 private static String formatDelay(int ms){return ms==500?"0.5s":(ms/1000)+"s";}
 private long localCountdownRemainingMs(long t){return localCountdownEnd<=0?0:Math.max(0,localCountdownEnd-t);}
 private void cancelLocalCountdown(){localCountdownEnd=0;h.removeCallbacks(localShutter);}
 private boolean isStorageFull(){return session.remainCapacityMb>=0&&(session.remainCapacityMb==0||(session.photoMode()&&session.remainPhotos==0)||(session.videoMode()&&session.remainTimeSec==0));}
 private void checkAlerts(long t){
  if(!longRunNotified&&appStartMs>0&&t-appStartMs>=LONG_RUN_MS){
   longRunNotified=true;
   KeepAliveService.notifyAlert(this,KeepAliveService.ALERT_LONG_RUNNING,"Action 遥控已运行 8 小时","应用长时间未关闭，如不再拍摄建议断开连接以节省电量");
  }
  if(!session.fresh(t))return;
  if(session.temperature>=2){
   if(!overheatNotified){overheatNotified=true;KeepAliveService.notifyAlert(this,KeepAliveService.ALERT_OVERHEAT,"相机过热警告","相机温度过高，已暂停拍摄，请检查散热");}
  }else{overheatNotified=false;}
  if(isStorageFull()){
   if(!storageFullNotified){storageFullNotified=true;KeepAliveService.notifyAlert(this,KeepAliveService.ALERT_STORAGE_FULL,"相机存储已满","存储空间不足，无法继续拍摄，请清理内存卡");}
  }else{storageFullNotified=false;}
 }
 private final Runnable longRunReminder=()->checkAlerts(now());
 private final Runnable localShutter=new Runnable(){public void run(){if(localCountdownEnd<=0)return;localCountdownEnd=0;if(session.photoMode()&&session.canRecord(now()))session.toggle(now());render();}};
 private final Runnable gpsTicker=new Runnable(){public void run(){pushGps();h.postDelayed(this,100);}};
 private final Runnable ticker=new Runnable(){public void run(){long t=now();if(fake!=null)for(byte[] b:fake.tick(t))session.receive(b,t);session.tick(t);checkAlerts(t);if(localCountdownEnd>0&&(!session.photoMode()||!session.canRecord(t)))cancelLocalCountdown();if(connecting&&t>setupDeadline)close("蓝牙连接/服务初始化超时");if(writing&&t>writeDeadline)close("蓝牙写入超时；结果未知，请查看相机");render();h.postDelayed(this,localCountdownEnd>0?150:500);}};
 @Override public void onCreate(Bundle b){super.onCreate(b);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  appStartMs=now();h.postDelayed(longRunReminder,LONG_RUN_MS);
  SharedPreferences sp=getSharedPreferences("settings",MODE_PRIVATE);
  keepAliveBg=sp.getBoolean("keep_alive_bg",true);
  quickLaunchShoot=sp.getBoolean("quick_launch_shoot",true);
  pairedAddress=sp.getString("paired_address",null);
  pairedName=sp.getString("paired_name",null);
  photoDelayMs=sp.getInt("photo_delay_ms",3000);
  photoDelayEnabled=sp.getBoolean("photo_delay_enabled",false);
  BluetoothManager manager=(BluetoothManager)getSystemService(BLUETOOTH_SERVICE);adapter=manager==null?null:manager.getAdapter();
  gps=new GpsController(this,()->render());
  showPage("home");
 }
 private TextView text(String value,int size){TextView v=new TextView(this);v.setText(value);v.setTextSize(size);v.setTextColor(0xfff7f5f1);v.setFontFeatureSettings("tnum");return v;}
 private Drawable icon(int resource,int color,int size){Drawable d=getDrawable(resource).mutate();d.setTint(color);d.setBounds(0,0,dp(size),dp(size));return d;}
 private void centerRecordContent(){if(record==null||record.getWidth()==0)return;int padding=Math.max(dp(8),(record.getWidth()-Math.round(record.getPaint().measureText(record.getText().toString()))-dp(36))/2);if(record.getPaddingLeft()!=padding)record.setPadding(padding,dp(8),padding,dp(8));}
 private GradientDrawable shape(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
 private Button button(String value){Button b=new Button(this);b.setText(value);b.setAllCaps(false);b.setTextSize(16);b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));b.setMinWidth(0);b.setMinimumWidth(0);b.setPadding(dp(12),dp(8),dp(12),dp(8));b.setTextColor(new ColorStateList(new int[][]{new int[]{android.R.attr.state_enabled},new int[]{}},new int[]{0xfff7f5f1,0xff777773}));b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),shape(SURFACE,28),null));return b;}
 private void add(View v,int height,int top){LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,height<0?height:dp(height));lp.topMargin=dp(top);root.addView(v,lp);}
 private void showPage(String name){
  if(!name.equals("home")&&scanning){stopScan();seen.clear();session.message="扫描已暂停";}
  page=name;recordDock=null;notice=null;status=null;details=null;gpsDetails=null;cameraTitle=null;scan=null;record=null;modeButton=null;modeArea=null;gpsButton=null;delayRow=null;delayButton=null;delayToggleButton=null;highlightButton=null;modeChoices.clear();
  scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setBackgroundColor(Color.BLACK);
  root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(dp(18),dp(8),dp(18),dp(16));scroll.addView(root);
  if(name.equals("home"))buildHome();
  else{
   Button back=button("返回");back.setContentDescription("返回主页");add(back,48,0);back.setOnClickListener(v->showPage(name.equals("about")||name.equals("debug")?"settings":"home"));
   TextView title=text(name.equals("settings")?"设置":name.equals("about")?"关于":name.equals("modes")?"选择模式":name.equals("gps")?"GPS":"Debug",22);title.setTypeface(null,Typeface.BOLD);add(title,-2,12);
   if(name.equals("settings"))buildSettings();
   else if(name.equals("about"))buildAbout();
   else if(name.equals("modes"))buildModes();
   else if(name.equals("gps")){gpsDetails=text("GPS已关闭",15);add(gpsDetails,-2,16);gpsButton=button("开启GPS");add(gpsButton,56,16);gpsButton.setOnClickListener(v->toggleGps());}
   else buildDebug();
  }
  View content=scroll;
  if(name.equals("home")&&getResources().getConfiguration().screenHeightDp<290){
   root.removeView(record);
   LinearLayout outer=new LinearLayout(this);outer.setOrientation(LinearLayout.VERTICAL);outer.setBackgroundColor(Color.BLACK);outer.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
   recordDock=new LinearLayout(this);recordDock.setPadding(dp(18),0,dp(18),dp(16));recordDock.addView(record,new LinearLayout.LayoutParams(-1,dp(88)));outer.addView(recordDock,new LinearLayout.LayoutParams(-1,-2));content=outer;
  }
  content.setOnApplyWindowInsetsListener((v,insets)->{v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());return insets;});
  setContentView(content);content.requestApplyInsets();render();
 }
 private void buildHome(){
  LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);
  LinearLayout labels=new LinearLayout(this);labels.setOrientation(LinearLayout.VERTICAL);
  cameraTitle=text(deviceName,16);cameraTitle.setSingleLine();cameraTitle.setEllipsize(TextUtils.TruncateAt.END);cameraTitle.setTypeface(null,Typeface.BOLD);labels.addView(cameraTitle);
  status=text("未连接",12);status.setTextColor(MUTED);labels.addView(status);
  header.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
  ImageButton settings=new ImageButton(this);settings.setContentDescription("设置");settings.setImageDrawable(icon(R.drawable.ic_settings,0xfff7f5f1,24));settings.setPadding(dp(13),dp(13),dp(13),dp(13));settings.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),shape(SURFACE,24),null));header.addView(settings,new LinearLayout.LayoutParams(dp(48),dp(48)));settings.setOnClickListener(v->showPage("settings"));add(header,48,0);
  notice=text("",14);notice.setTextColor(MUTED);add(notice,-2,8);
  modeArea=new LinearLayout(this);modeArea.setOrientation(LinearLayout.VERTICAL);modeArea.setGravity(Gravity.CENTER);modeArea.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22ffca7a),shape(Color.BLACK,24),null));modeArea.setOnClickListener(v->chooseMode());modeArea.setContentDescription("切换模式");
  details=text("普通录像",25);details.setTypeface(null,Typeface.BOLD);details.setGravity(Gravity.CENTER);details.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);modeArea.addView(details);
  modeButton=text("切换模式",16);modeButton.setTextColor(AMBER);modeButton.setGravity(Gravity.CENTER);modeButton.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);modeButton.setCompoundDrawables(null,null,icon(R.drawable.ic_chevron_right,AMBER,18),null);modeButton.setCompoundDrawablePadding(dp(2));modeArea.addView(modeButton,new LinearLayout.LayoutParams(-2,-2));add(modeArea,64,8);
  delayRow=new LinearLayout(this);delayRow.setOrientation(LinearLayout.HORIZONTAL);delayRow.setGravity(Gravity.CENTER_VERTICAL);
  delayButton=button("延时 3s");delayButton.setSingleLine(true);delayButton.setEllipsize(TextUtils.TruncateAt.END);delayButton.setOnClickListener(v->cyclePhotoDelay());
  delayRow.addView(delayButton,new LinearLayout.LayoutParams(0,dp(48),1));
  delayToggleButton=button("关");delayToggleButton.setSingleLine(true);delayToggleButton.setOnClickListener(v->togglePhotoDelay());
  LinearLayout.LayoutParams tlp=new LinearLayout.LayoutParams(dp(64),dp(48));tlp.leftMargin=dp(8);delayRow.addView(delayToggleButton,tlp);
  add(delayRow,48,8);
  highlightButton=button("★ 打高光标记");highlightButton.setTextColor(AMBER);highlightButton.setSingleLine(true);add(highlightButton,48,8);highlightButton.setOnClickListener(v->{if(session.sendHighlight(now()))Toast.makeText(this,"已打高光标记",Toast.LENGTH_SHORT).show();});
  gpsButton=button("GPS 已关闭");gpsButton.setCompoundDrawables(icon(R.drawable.ic_location_on,MUTED,20),null,icon(R.drawable.ic_chevron_right,MUTED,16),null);gpsButton.setCompoundDrawablePadding(dp(4));gpsButton.setSingleLine(true);gpsButton.setEllipsize(TextUtils.TruncateAt.END);add(gpsButton,48,8);gpsButton.setOnClickListener(v->showPage("gps"));
  record=button("开始录像");record.setTextSize(20);record.setTypeface(null,Typeface.BOLD);record.setTextColor(INK);record.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22000000),shape(AMBER,44),null));record.setCompoundDrawables(icon(R.drawable.ic_radio_button_checked,INK,24),null,null,null);record.setCompoundDrawablePadding(dp(8));record.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->centerRecordContent());add(record,88,12);record.setOnClickListener(v->onRecordClick());
  scan=button("连接相机");scan.setTextColor(INK);scan.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22000000),shape(AMBER,32),null));add(scan,64,20);scan.setOnClickListener(v->connectOrScan());
  devices=new LinearLayout(this);devices.setOrientation(LinearLayout.VERTICAL);add(devices,-2,8);
 }
 private void buildSettings(){
  Button connection=button(gatt!=null||fake!=null||connecting||scanning?"断开连接":pairedAddress!=null?"重连相机":"连接相机");add(connection,56,12);connection.setOnClickListener(v->{if(gatt!=null||fake!=null||connecting||scanning){close("已断开");showPage("home");}else{showPage("home");connectOrScan();}});
  Button bg=button("后台保持连接："+(keepAliveBg?"开":"关"));add(bg,56,8);bg.setOnClickListener(v->{keepAliveBg=!keepAliveBg;getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("keep_alive_bg",keepAliveBg).apply();bg.setText("后台保持连接："+(keepAliveBg?"开":"关"));syncKeepAliveService();});
  Button ql=button("快捷唤起即拍："+(quickLaunchShoot?"开":"关"));add(ql,56,8);ql.setOnClickListener(v->{quickLaunchShoot=!quickLaunchShoot;getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("quick_launch_shoot",quickLaunchShoot).apply();ql.setText("快捷唤起即拍："+(quickLaunchShoot?"开":"关"));});
  if(pairedAddress!=null){Button clear=button("清除配对");add(clear,56,8);clear.setOnClickListener(v->confirmClearPairing());}
  Button about=button("关于");add(about,48,8);about.setOnClickListener(v->showPage("about"));
  if(debugGate.enabled()){Button debug=button("Debug");add(debug,48,8);debug.setOnClickListener(v->showPage("debug"));}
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
  add(text("Action 手表遥控",18),-2,16);
  Button version=button("版本 0.3");add(version,56,12);version.setOnClickListener(v->{if(debugGate.tap(now())){Toast.makeText(this,"调试菜单已开启",Toast.LENGTH_SHORT).show();showPage("settings");}});
  TextView note=text("可在设置中切换后台保持连接。彻底退出应用会断开连接并停止GPS。正在录制的视频请在相机上结束。",14);note.setTextColor(MUTED);add(note,-2,16);
 }
 private void buildModes(){
  int[] values={1,0,2,5,10,40};
  for(int value:values){Button b=button(RemoteSession.modeName(value));b.setTag(value);modeChoices.add(b);add(b,56,8);b.setOnClickListener(v->{if(session.canSwitchMode(now())){session.switchMode(value,now());showPage("home");}});}
 }
 private void buildDebug(){
  Button connect=button(fake==null?"连接模拟设备":"退出模拟");connect.setEnabled(fake!=null||(gatt==null&&!scanning&&!connecting));add(connect,56,12);connect.setOnClickListener(v->{if(fake==null)startSimulation();else close("已断开");showPage("home");});
  if(fake!=null){Button faults=button("模拟测试");add(faults,48,8);faults.setOnClickListener(v->simulationOptions());}
  gpsDetails=text("",14);add(gpsDetails,-2,12);
  Button disable=button("关闭Debug");add(disable,48,12);disable.setOnClickListener(v->{debugGate.disable();if(fake!=null)close("已断开");showPage("settings");});
 }
 private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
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
   close("扫描中…");devices.removeAllViews();seen.clear();showAllDevices=allDevices;scanner=adapter.getBluetoothLeScanner();if(scanner==null){close("蓝牙扫描不可用");return;}
   scanning=true;scan.setEnabled(false);scanCallback=newScanCallback(generation);scanner.startScan(null,new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),scanCallback);
   int token=generation;h.postDelayed(()->{if(token!=generation||!scanning)return;stopScan();
    if(seen.isEmpty()){
     session.message=showAllDevices?"未发现设备：检查相机蓝牙、定位开关和权限":"未发现相机，可重试或扫描全部设备";
     if(!showAllDevices&&devices!=null){Button all=button("扫描全部 BLE 设备");all.setOnClickListener(v->requestScan(true));devices.addView(all);}
    }else{session.message="扫描结束，请选择你的相机";}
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
    final String displayName=name!=null?name:"未命名 BLE 设备";seen.add(address);Button b=button(displayName+"\n"+address+" · "+r.getRssi()+" dBm");devices.addView(b);b.setOnClickListener(v->connect(d,displayName));
   }catch(SecurityException e){close("蓝牙权限已撤回");}
  });}
  @Override public void onScanFailed(int errorCode){h.post(()->{if(scanning&&token==generation)close("扫描失败，代码 "+errorCode+"；稍候重试");});}
 };}
 private void stopScan(){if(scanning&&scanner!=null){try{scanner.stopScan(scanCallback);}catch(SecurityException ignored){}}scanning=false;}
 private void connect(BluetoothDevice d,String preferredName){
  close("正在连接…");devices.removeAllViews();connecting=true;setupDeadline=now()+18000;pendingAddress=d.getAddress();
  try{String n=preferredName!=null&&!preferredName.isEmpty()&&!preferredName.equals("未命名 BLE 设备")?preferredName:d.getName();deviceName=n==null?"Action 相机":n;gatt=d.connectGatt(this,false,callback,BluetoothDevice.TRANSPORT_LE);if(gatt==null)close("无法创建蓝牙连接");else syncKeepAliveService();}catch(SecurityException e){close("蓝牙权限不足");}render();
 }
 private boolean current(BluetoothGatt g){return g==gatt;}
 private final BluetoothGattCallback callback=new BluetoothGattCallback(){
  @Override public void onConnectionStateChange(BluetoothGatt g,int code,int state){h.post(()->{if(!current(g)){try{g.close();}catch(SecurityException ignored){}return;}if(code!=BluetoothGatt.GATT_SUCCESS||state==BluetoothProfile.STATE_DISCONNECTED){close("连接已断开 ("+code+")，请查看相机");return;}if(state==BluetoothProfile.STATE_CONNECTED){try{session.message="发现相机服务…";if(!g.discoverServices())close("服务发现未启动");}catch(SecurityException e){close("蓝牙权限不足");}}});}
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
  // Android does not expose its local hardware MAC to ordinary apps. Persistent random
  // application identifier is experimental; camera acceptance must be verified on hardware.
  android.content.SharedPreferences prefs=getSharedPreferences("identity",MODE_PRIVATE);String saved=prefs.getString("id",null);byte[] identity=new byte[10];SecureRandom random=new SecureRandom();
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
  }
  checkAlerts(now());
  render();
 }
 private void render(){
  boolean hasTransport=gatt!=null||fake!=null||connecting;
  boolean gpsOn=simulationGps||(gps!=null&&gps.active());
  GpsData.Fix f=fake!=null?fakeFix:gps==null?null:gps.fix();boolean valid=GpsData.invalidReason(f,now())==null;
  String gpsState=gpsOn?(valid?"定位正常":"正在定位"):(gps==null?"已关闭":gps.message);
  if(status!=null){
   boolean longMessage=session.message.length()>14;
   notice.setVisibility(longMessage?View.VISIBLE:View.GONE);
   notice.setText(longMessage?session.message:"");
   boolean full=session.fresh(now())&&isStorageFull();
   String base=(fake!=null?"模拟 · ":"")+(full?"存储已满":longMessage?(session.fresh(now())?"已连接":hasTransport?"连接中":"未连接"):session.message);
   if(session.fresh(now())&&session.battery>=0){
    base+=" · "+session.battery+"%";
    if(session.remainCapacityMb>=0)base+=" · "+(session.remainCapacityMb>=1024?String.format(Locale.ROOT,"%.0fG",session.remainCapacityMb/1024.0):session.remainCapacityMb+"M");
   }
   status.setText(base);
   status.setTextColor((session.temperature>=2||full)?0xffff7b6b:(fake!=null||session.powerMode==3)?AMBER:session.fresh(now())?0xffa6e7c4:MUTED);
   cameraTitle.setText(hasTransport||pairedName==null?deviceName:pairedName);
  }
  if(details!=null){details.setVisibility(hasTransport?View.VISIBLE:View.GONE);details.setText(session.powerMode==3?"已休眠":session.recording()?String.format(Locale.ROOT,"%02d:%02d",session.seconds/60,session.seconds%60):RemoteSession.modeName(session.mode));}
  if(recordDock!=null)recordDock.setVisibility(hasTransport?View.VISIBLE:View.GONE);
  long localRemMs=localCountdownRemainingMs(now());
  if(record!=null){
   record.setVisibility(hasTransport?View.VISIBLE:View.GONE);
   boolean localCounting=localRemMs>0;
   record.setEnabled(localCounting||session.canRecord(now()));
   record.setAlpha(record.isEnabled()?1f:0.5f);
   String text;
   if(localCounting){
    String remLabel=photoDelayMs==500?"0.5s":((localRemMs+999)/1000)+"s";
    text="取消 ("+remLabel+")";
   }else if(session.photoMode()){
    if(session.photoCountdown>0)text="倒计时 "+session.photoCountdown+"s";
    else text=(session.pendingRecord||session.cameraStatus==3)?"正在拍照…":"开始拍照";
   }else{
    text=session.pendingRecord?(session.recording()?"正在停止…":"正在开始…"):session.recording()?"停止录像":"开始录像";
   }
   record.setText(text);
   record.setCompoundDrawables(icon((localCounting||session.recording())?R.drawable.ic_stop:R.drawable.ic_radio_button_checked,INK,28),null,null,null);
   centerRecordContent();
  }
  if(delayRow!=null){
   boolean showDelay=hasTransport&&session.photoMode()&&session.powerMode!=3;
   delayRow.setVisibility(showDelay?View.VISIBLE:View.GONE);
   boolean canEditDelay=localRemMs==0&&session.canRecord(now());
   delayButton.setEnabled(canEditDelay);
   delayButton.setAlpha(canEditDelay?(photoDelayEnabled?1f:0.75f):0.5f);
   delayButton.setText("延时 "+formatDelay(photoDelayMs));
   delayToggleButton.setEnabled(canEditDelay);
   delayToggleButton.setAlpha(canEditDelay?1f:0.5f);
   delayToggleButton.setText(photoDelayEnabled?"开":"关");
   delayToggleButton.setTextColor(photoDelayEnabled?AMBER:MUTED);
  }
  if(highlightButton!=null){
   boolean showHighlight=hasTransport&&session.recording();
   highlightButton.setVisibility(showHighlight?View.VISIBLE:View.GONE);
   highlightButton.setEnabled(session.canHighlight(now()));
   highlightButton.setAlpha(highlightButton.isEnabled()?1f:0.5f);
  }
  if(modeArea!=null){modeArea.setVisibility(hasTransport?View.VISIBLE:View.GONE);modeArea.setEnabled(localRemMs==0&&session.canSwitchMode(now()));modeArea.setContentDescription(RemoteSession.modeName(session.mode)+"，切换模式");}
  if(modeButton!=null){modeButton.setVisibility(hasTransport?View.VISIBLE:View.GONE);modeButton.setEnabled(localRemMs==0&&session.canSwitchMode(now()));modeButton.setAlpha(modeButton.isEnabled()?1f:0.5f);modeButton.setText(session.pendingMode?"正在切换…":"切换模式");}
  if(scan!=null){scan.setVisibility(hasTransport?View.GONE:View.VISIBLE);scan.setEnabled(!scanning);scan.setText(scanning?"扫描中…":pairedAddress!=null?"重连相机":"连接相机");}
  if(gpsButton!=null){
   if(page.equals("home")){gpsButton.setVisibility(hasTransport?View.VISIBLE:View.GONE);gpsButton.setText(gpsOn?(valid?"GPS正常":"GPS定位"):"GPS关闭");gpsButton.setContentDescription("GPS，"+(gpsOn?gpsState:"已关闭"));}
   else{gpsButton.setEnabled(gpsOn||session.fresh(now()));gpsButton.setText(gpsOn?"关闭GPS":fake!=null?"开启模拟GPS":"开启GPS");}
  }
  if(gpsDetails!=null){
   if(page.equals("debug"))gpsDetails.setText(String.format(Locale.CHINA,"采样 %.1f Hz\n发送上限 10 Hz\n已发送 %d 帧",fake!=null?1.0:gps.sampleHz,gpsSent));
   else gpsDetails.setText((fake!=null?"模拟GPS · ":"")+(fake==null&&gpsOn&&!valid?(f!=null?"定位已过期，等待更新":gps.message):gpsState));
  }
  for(Button b:modeChoices){int mode=(Integer)b.getTag();b.setEnabled(session.canSwitchMode(now()));b.setText(RemoteSession.modeName(mode)+(session.mode==mode?" · 当前":""));b.setTextColor(session.mode==mode?AMBER:0xfff7f5f1);}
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
  if(localCountdownEnd>0){cancelLocalCountdown();render();return;}
  long t=now();
  if(!session.canRecord(t))return;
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
  if(fake==null&&session.powerMode==3){gps.stop();gps.message="相机休眠，GPS推送已停止";render();return;}
  if(fake==null&&checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){gps.stop();gps.message="定位权限已撤回，推送停止";render();return;}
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
 @Override protected void onStart(){super.onStart();h.removeCallbacks(ticker);h.removeCallbacks(gpsTicker);h.post(ticker);h.post(gpsTicker);render();}
 @Override protected void onStop(){super.onStop();if(keepAliveBg&&hasActiveLink()){stopScan();syncKeepAliveService();}else{h.removeCallbacks(ticker);h.removeCallbacks(gpsTicker);debugGate.disable();close(hasActiveLink()?"已断开，请重新连接":"未连接");showPage("home");}}
 @Override public void onBackPressed(){if(!page.equals("home"))showPage(page.equals("about")||page.equals("debug")?"settings":"home");else super.onBackPressed();}
 @Override protected void onDestroy(){KeepAliveService.stop(this);close("已断开");h.removeCallbacksAndMessages(null);super.onDestroy();}
}
