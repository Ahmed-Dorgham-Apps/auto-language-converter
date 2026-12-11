package org.planetblindtech.readspeakerport;

import android.media.AudioFormat;
import android.content.Context;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import android.speech.tts.Voice;
import android.util.Log;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Offline ReadSpeaker provider registered with Android's Text-to-Speech framework. */
public final class ReadSpeakerTtsService extends TextToSpeechService {
    private static final String TAG="ReadSpeakerTTS";
    private final AtomicLong generation=new AtomicLong();
    private volatile List<StandaloneRuntime.Voice> voices=Collections.emptyList();
    private volatile StandaloneRuntime.Voice activeVoice;

    @Override public void onCreate(){super.onCreate();try{voices=StandaloneRuntime.catalog(this);}catch(Exception e){Log.e(TAG,"Voice catalogue unavailable",e);}}

    @Override public List<Voice> onGetVoices(){
        List<Voice> out=new ArrayList<>();
        for(StandaloneRuntime.Voice v:voices){try{if(StandaloneRuntime.isVoiceDownloaded(this,v))out.add(new Voice(v.id,Locale.forLanguageTag(v.locale),Voice.QUALITY_HIGH,Voice.LATENCY_NORMAL,false,Collections.<String>emptySet()));}catch(Exception e){Log.w(TAG,"Cannot inspect voice "+v.id,e);}}
        Log.i(TAG,"onGetVoices returning "+out.size()+" downloaded voice(s)");return out;
    }
    @Override public String onGetDefaultVoiceNameFor(String language,String country,String variant){StandaloneRuntime.Voice v=matchDownloaded(language,country,variant);return v==null?null:v.id;}
    @Override public int onIsValidVoiceName(String name){return findDownloaded(name)==null?TextToSpeech.ERROR_NOT_INSTALLED_YET:TextToSpeech.SUCCESS;}
    @Override public int onLoadVoice(String name){StandaloneRuntime.Voice v=findDownloaded(name);if(v==null)return TextToSpeech.ERROR_NOT_INSTALLED_YET;getSharedPreferences("standalone_readspeak",MODE_PRIVATE).edit().putString("tts_voice",v.id).apply();activeVoice=v;StandaloneRuntime.prewarm(this,v);return TextToSpeech.SUCCESS;}

    @Override protected String[] onGetLanguage(){
        String id=getSharedPreferences("standalone_readspeak",MODE_PRIVATE).getString("tts_voice","");StandaloneRuntime.Voice v=findDownloaded(id);if(v==null)v=firstDownloaded();if(v==null&&!voices.isEmpty())v=voices.get(0);
        if(v==null)return new String[]{"eng","GBR",""};Locale l=Locale.forLanguageTag(v.locale);return new String[]{iso3Language(l),iso3Country(l),l.getVariant()};
    }
    @Override protected int onIsLanguageAvailable(String language,String country,String variant){
        StandaloneRuntime.Voice v=matchDownloaded(language,country,variant);if(v==null){for(StandaloneRuntime.Voice item:voices)if(languageMatches(Locale.forLanguageTag(item.locale),language))return TextToSpeech.LANG_MISSING_DATA;return TextToSpeech.LANG_NOT_SUPPORTED;}return languageStatus(v,language,country,variant);
    }
    @Override protected int onLoadLanguage(String language,String country,String variant){
        StandaloneRuntime.Voice v=matchDownloaded(language,country,variant);if(v==null)return onIsLanguageAvailable(language,country,variant)==TextToSpeech.LANG_NOT_SUPPORTED?TextToSpeech.LANG_NOT_SUPPORTED:TextToSpeech.LANG_MISSING_DATA;getSharedPreferences("standalone_readspeak",MODE_PRIVATE).edit().putString("tts_voice",v.id).apply();activeVoice=v;StandaloneRuntime.prewarm(this,v);return languageStatus(v,language,country,variant);
    }
    @Override protected Set<String> onGetFeaturesForLanguage(String language,String country,String variant){return Collections.emptySet();}

    @Override protected void onSynthesizeText(SynthesisRequest request,SynthesisCallback callback){
        long token=generation.get();String requestedName=request.getVoiceName(),language=request.getLanguage(),country=request.getCountry();String currentVoice="<unresolved>";
        try{
            CharSequence input=request.getCharSequenceText();String text=input==null?"":input.toString();
            Log.i(TAG,"synthesis request name="+requestedName+" locale="+language+"-"+country+" chars="+text.length());
            StandaloneRuntime.Voice voice=findDownloaded(requestedName);if(voice==null)voice=matchDownloaded(language,country,request.getVariant());
            if(voice==null){ttsFailure("voice-resolution",requestedName,language,country,TextToSpeech.ERROR_NOT_INSTALLED_YET,"No downloaded voice matched");callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET);return;}
            currentVoice=voice.id;activeVoice=voice;if(text.isEmpty()){ttsFailure("empty-text",currentVoice,language,country,TextToSpeech.ERROR_SYNTHESIS,"Empty text");callback.error(TextToSpeech.ERROR_SYNTHESIS);return;}
            int started=callback.start(22050,AudioFormat.ENCODING_PCM_16BIT,1);if(started!=TextToSpeech.SUCCESS){ttsFailure("callback-start",currentVoice,language,country,started,"start(22050, PCM_16BIT, mono) failed");callback.error(started);return;}
            List<String> pieces=split(text,StandaloneRuntime.charsetFor(voice.codePage),1489);int rate=Math.max(25,Math.min(300,request.getSpeechRate()));int pitch=Math.max(25,Math.min(200,request.getPitch()));int max=callback.getMaxBufferSize();if(max<2)max=8192;max&=~1;final int chunkMax=max;
            for(String piece:pieces){
                if(generation.get()!=token){StandaloneRuntime.cancel();return;}
                StandaloneRuntime.synthesizeStream(this,voice,piece,rate,pitch,(pcm,length)->{for(int off=0;off<length;){int n=Math.min(chunkMax,length-off)&~1;if(n<=0)break;int rc=callback.audioAvailable(pcm,off,n);if(rc!=TextToSpeech.SUCCESS)throw new java.io.IOException("SynthesisCallback.audioAvailable returned "+rc);off+=n;}});
            }
            if(generation.get()!=token){StandaloneRuntime.cancel();return;}Log.i(TAG,"PCM delivered for "+currentVoice);callback.done();
        }catch(StandaloneRuntime.PcmSinkException e){Log.i(TAG,"Utterance output was rejected/cancelled by the TTS client");StandaloneRuntime.Voice v=activeVoice;if(v!=null)StandaloneRuntime.prewarm(this,v);}
        catch(StandaloneRuntime.SynthesisCancelledException e){Log.i(TAG,"Utterance cancelled");}
        catch(Exception e){String detail=Log.getStackTraceString(e);ttsFailure("exception",currentVoice,language,country,TextToSpeech.ERROR_SYNTHESIS,detail);Log.e(TAG,"Synthesis failed",e);callback.error(TextToSpeech.ERROR_SYNTHESIS);}
    }
    private void ttsFailure(String stage,String voice,String language,String country,int code,String detail){Log.e(TAG,"TTS_SERVICE_FAILURE stage="+stage+" voice="+voice+" locale="+language+"-"+country+" code="+code+"\n"+detail);}
    @Override protected void onStop(){generation.incrementAndGet();StandaloneRuntime.cancel();StandaloneRuntime.Voice v=activeVoice;if(v!=null)StandaloneRuntime.prewarm(this,v);}
    @Override public void onDestroy(){generation.incrementAndGet();StandaloneRuntime.closeRuntime(this);super.onDestroy();}

    private StandaloneRuntime.Voice find(String id){if(id==null)return null;for(StandaloneRuntime.Voice v:voices)if(v.id.equals(id))return v;return null;}
    private StandaloneRuntime.Voice findDownloaded(String id){StandaloneRuntime.Voice v=find(id);try{return v!=null&&StandaloneRuntime.isVoiceDownloaded(this,v)?v:null;}catch(Exception e){return null;}}
    private StandaloneRuntime.Voice firstDownloaded(){for(StandaloneRuntime.Voice v:voices)try{if(StandaloneRuntime.isVoiceDownloaded(this,v))return v;}catch(Exception ignored){}return null;}
    private StandaloneRuntime.Voice matchDownloaded(String language,String country,String variant){
        if(language==null)return null;StandaloneRuntime.Voice fallback=null;
        for(StandaloneRuntime.Voice v:voices){Locale l=Locale.forLanguageTag(v.locale);if(!languageMatches(l,language))continue;try{if(!StandaloneRuntime.isVoiceDownloaded(this,v))continue;}catch(Exception e){continue;}if(fallback==null)fallback=v;if(country!=null&&!country.isEmpty()&&!countryMatches(l,country))continue;if(variant!=null&&!variant.isEmpty()&&!l.getVariant().equalsIgnoreCase(variant))continue;return v;}return fallback;
    }
    private int languageStatus(StandaloneRuntime.Voice voice,String language,String country,String variant){Locale l=Locale.forLanguageTag(voice.locale);if(variant!=null&&!variant.isEmpty()&&l.getVariant().equalsIgnoreCase(variant))return TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE;if(country!=null&&!country.isEmpty()&&countryMatches(l,country))return TextToSpeech.LANG_COUNTRY_AVAILABLE;return TextToSpeech.LANG_AVAILABLE;}
    private static boolean languageMatches(Locale l,String code){return code!=null&&(l.getLanguage().equalsIgnoreCase(code)||iso3Language(l).equalsIgnoreCase(code));}
    private static boolean countryMatches(Locale l,String code){return code!=null&&(l.getCountry().equalsIgnoreCase(code)||iso3Country(l).equalsIgnoreCase(code));}
    private static String iso3Language(Locale l){try{return l.getISO3Language();}catch(Exception e){return l.getLanguage();}}
    private static String iso3Country(Locale l){if(l.getCountry().isEmpty())return "";try{return l.getISO3Country();}catch(Exception e){return l.getCountry();}}
    static ArrayList<String> voiceCodes(Context c,boolean wantDownloaded)throws Exception {
        ArrayList<String> out=new ArrayList<>();java.util.HashSet<String> seen=new java.util.HashSet<>();
        for(StandaloneRuntime.Voice v:StandaloneRuntime.catalog(c)){boolean ready=StandaloneRuntime.isVoiceDownloaded(c,v);if(ready!=wantDownloaded)continue;Locale l=Locale.forLanguageTag(v.locale);String code=iso3Language(l)+(l.getCountry().isEmpty()?"":"-"+iso3Country(l));if(seen.add(code))out.add(code);}
        return out;
    }
    private static List<String> split(String text,Charset charset,int max){List<String> out=new ArrayList<>();StringBuilder b=new StringBuilder();int bytes=0;for(int i=0;i<text.length();){int cp=text.codePointAt(i);String s=new String(Character.toChars(cp));int n=s.getBytes(charset).length;if(n>max){s="?";n=s.getBytes(charset).length;}if(bytes+n>max&&b.length()>0){out.add(b.toString());b.setLength(0);bytes=0;}b.append(s);bytes+=n;i+=Character.charCount(cp);}if(b.length()>0)out.add(b.toString());return out;}
}
