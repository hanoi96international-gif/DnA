package de.ayutv.testvpn;

import android.app.assist.AssistStructure;
import android.os.CancellationSignal;
import android.service.autofill.AutofillService;
import android.service.autofill.FillCallback;
import android.service.autofill.FillContext;
import android.service.autofill.FillRequest;
import android.service.autofill.SaveCallback;
import android.service.autofill.SaveRequest;
import android.util.Log;

/** Ein Passwort-Manager, der nur aufschreibt, was er von der Seite zu sehen bekommt. Siehe PrivateWindowTest. */
public class TestFill extends AutofillService {
    @Override
    public void onFillRequest(FillRequest request, CancellationSignal cancel, FillCallback callback) {
        for (FillContext context : request.getFillContexts()) {
            AssistStructure page = context.getStructure();
            Log.i("TestFill", "gefragt von " + page.getActivityComponent().getShortClassName());
            for (int i = 0; i < page.getWindowNodeCount(); i++) read(page.getWindowNodeAt(i).getRootViewNode());
        }
        Log.i("TestFill", "fertig");
        callback.onSuccess(null);
    }

    private static void read(AssistStructure.ViewNode node) {
        Log.i("TestFill", node.getClassName() + ", Text " + node.getText() + ", Wert " + node.getAutofillValue() + ", Beschreibung " + node.getContentDescription());
        for (int i = 0; i < node.getChildCount(); i++) read(node.getChildAt(i));
    }

    @Override
    public void onSaveRequest(SaveRequest request, SaveCallback callback) {
        callback.onSuccess();
    }
}
