package org.planetblindtech.readspeakerport;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import java.util.ArrayList;

public final class CheckVoiceDataActivity extends Activity {
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        Intent result=new Intent();
        try{
            ArrayList<String> available=ReadSpeakerTtsService.voiceCodes(this,true);
            ArrayList<String> unavailable=ReadSpeakerTtsService.voiceCodes(this,false);
            result.putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES,available);
            result.putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES,unavailable);
            setResult(available.isEmpty()?TextToSpeech.Engine.CHECK_VOICE_DATA_FAIL:TextToSpeech.Engine.CHECK_VOICE_DATA_PASS,result);
        }catch(Exception e){setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_FAIL,result);}
        finish();
    }
}
