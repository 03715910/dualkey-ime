package io.github.user03715910.dualkey.fixtures;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.*;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.*;
import android.widget.*;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.Collections;

/** Test APK only. Emits fixed case labels and geometry, never actual field content. */
public final class DisplayEditorFixture extends Activity {
    private EditText editor;
    private boolean noAnchor;
    private String id;
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        id=getIntent().getStringExtra("case");
        if (id==null || !id.matches("[a-z][a-z0-9]{0,16}")) { finish(); return; }
        noAnchor=getIntent().getBooleanExtra("noAnchor",false);
        FrameLayout root=new FrameLayout(this);
        editor=new EditText(this) {
            @Override public InputConnection onCreateInputConnection(EditorInfo info) {
                InputConnection base=super.onCreateInputConnection(info);
                if (base==null || !noAnchor) return base;
                return new InputConnectionWrapper(base,false) {
                    @Override public boolean requestCursorUpdates(int mode) { return false; }
                    @Override public boolean requestCursorUpdates(int mode,int filter) { return false; }
                };
            }
            @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(info);
                if (noAnchor) info.setAvailableExtraData(Collections.emptyList());
            }
            @Override public void addExtraDataToAccessibilityNodeInfo(AccessibilityNodeInfo info,String key,Bundle args) {
                if (noAnchor && AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY.equals(key)) return;
                super.addExtraDataToAccessibilityNodeInfo(info,key,args);
            }
        };
        // Intentionally use identical package/class/view ID in both tasks; fieldId can't disambiguate displays.
        editor.setId(0x00d4a101);
        editor.setSingleLine(true); editor.setInputType(InputType.TYPE_CLASS_TEXT);
        editor.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        editor.setShowSoftInputOnFocus(false); editor.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        editor.setTextSize(18); editor.setFocusableInTouchMode(true);
        int h=Math.round(48*getResources().getDisplayMetrics().density);
        FrameLayout.LayoutParams field=new FrameLayout.LayoutParams(-1,h);
        root.addView(editor,field);
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)-> {
            int target=(b-t)*56/100;
            if (field.topMargin!=target) { field.topMargin=target; editor.setLayoutParams(field); }
        });
        setContentView(root); editor.requestFocus();
    }
    @Override public void dump(String prefix,FileDescriptor fd,PrintWriter out,String[] args) {
        // Intentionally skip super.dump(): do not collect complete View/window/field data.
        if (editor==null || editor.getDisplay()==null) return;
        String s=editor.getText().toString();
        String kind=s.isEmpty()?"empty":"きょう".equals(s)?"reading":"今日".equals(s)?"converted":"other";
        int[] xy=new int[2]; editor.getLocationOnScreen(xy);
        boolean composing=BaseInputConnection.getComposingSpanStart(editor.getText())>=0;
        out.println("DualKeyCase id="+id+" display="+editor.getDisplay().getDisplayId()+
                " focused="+hasWindowFocus()+" editor="+editor.hasFocus()+" value="+kind+" composing="+composing+
                " box="+xy[0]+","+xy[1]+","+(xy[0]+editor.getWidth())+","+(xy[1]+editor.getHeight()));
    }
}
