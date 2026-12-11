package org.planetblindtech.readspeakerport;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;

public final class GetSampleTextActivity extends Activity {
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);Intent result=new Intent();result.putExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT,"This is a sample of ReadSpeaker speech.");setResult(TextToSpeech.LANG_AVAILABLE,result);finish();
    }
}
