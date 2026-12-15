package com.algo.autotrader
import android.app.Activity
import android.os.Bundle
import android.webkit.*
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
class MainActivity:Activity(){
 private lateinit var web:WebView
 private val prefs by lazy{getSharedPreferences("secure_api",MODE_PRIVATE)}
 private val alias="algo_binance_aes_key"
 private var fileChooser:ValueCallback<Array<android.net.Uri>>?=null
 private val pickFile=701
 override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);web=WebView(this);web.settings.javaScriptEnabled=true;web.settings.domStorageEnabled=true;web.settings.allowFileAccess=true;web.settings.allowContentAccess=false;web.webViewClient=WebViewClient()
 web.webChromeClient=object:WebChromeClient(){
  override fun onShowFileChooser(v:WebView?,cb:ValueCallback<Array<android.net.Uri>>?,params:FileChooserParams?):Boolean{
   fileChooser?.onReceiveValue(null);fileChooser=cb
   val intent=Intent(Intent.ACTION_GET_CONTENT).apply{type="text/csv";addCategory(Intent.CATEGORY_OPENABLE)}
   startActivityForResult(Intent.createChooser(intent,"اختر ملف CSV"),pickFile)
   return true
  }
 }
 web.addJavascriptInterface(Bridge(),"AlgoNative");setContentView(web);web.loadUrl("file:///android_asset/index.html")}
 override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
  super.onActivityResult(requestCode,resultCode,data)
  if(requestCode==pickFile){fileChooser?.onReceiveValue(if(resultCode==RESULT_OK&&data?.data!=null) arrayOf(data.data!!) else null);fileChooser=null}
 }
 private fun aesKey():java.security.Key{val ks=java.security.KeyStore.getInstance("AndroidKeyStore").apply{load(null)};if(ks.containsAlias(alias))return ks.getKey(alias,null);val g=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");g.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());return g.generateKey()}
 private fun enc(s:String):String{val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,aesKey());return Base64.encodeToString(c.iv+c.doFinal(s.toByteArray()),Base64.NO_WRAP)}
 private fun dec(s:String):String{val b=Base64.decode(s,Base64.NO_WRAP);val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,aesKey(),javax.crypto.spec.GCMParameterSpec(128,b.copyOfRange(0,12)));return String(c.doFinal(b.copyOfRange(12,b.size)))}
 inner class Bridge{
 @JavascriptInterface fun saveApiKeys(k:String,s:String):Boolean=try{prefs.edit().putString("key",enc(k)).putString("secret",enc(s)).commit()}catch(e:Exception){false}
 @JavascriptInterface fun testBinanceConnection():Boolean=try{val k=dec(prefs.getString("key",null)?:return false);val s=dec(prefs.getString("secret",null)?:return false);val q="timestamp=${System.currentTimeMillis()}&recvWindow=5000";val m=Mac.getInstance("HmacSHA256");m.init(SecretKeySpec(s.toByteArray(),"HmacSHA256"));val sig=m.doFinal(q.toByteArray()).joinToString(""){"%02x".format(it)};val c=URL("https://api.binance.com/api/v3/account?$q&signature=$sig").openConnection() as HttpURLConnection;c.requestMethod="GET";c.connectTimeout=8000;c.readTimeout=8000;c.setRequestProperty("X-MBX-APIKEY",k);val ok=c.responseCode==200;c.disconnect();ok}catch(e:Exception){false}
 }}
