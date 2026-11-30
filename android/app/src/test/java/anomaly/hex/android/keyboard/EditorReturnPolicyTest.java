package anomaly.hex.android.keyboard;

import static org.junit.Assert.*;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import org.junit.Test;

public final class EditorReturnPolicyTest {

  @Test
  public void browserUrlBarWithUnspecifiedActionBecomesGoSubmit() {
    int urlType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
    var d = EditorReturnPolicy.resolve(urlType, EditorInfo.IME_ACTION_UNSPECIFIED, null, 0);
    assertEquals("Go", d.label());
    assertEquals(EditorInfo.IME_ACTION_GO, d.editorAction());
    assertEquals(EditorReturnPolicy.Behavior.PERFORM_ACTION, d.behavior());
  }

  @Test
  public void browserUrlBarEvenWithMultiLineFlagStillBecomesGoSubmit() {
    int urlMulti = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    var d = EditorReturnPolicy.resolve(urlMulti, EditorInfo.IME_ACTION_GO, null, 0);
    assertEquals("Go", d.label());
    assertEquals(EditorReturnPolicy.Behavior.PERFORM_ACTION, d.behavior());
  }

  @Test
  public void singleLineWebInputBecomesGoSubmit() {
    int webType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
    var d = EditorReturnPolicy.resolve(webType, EditorInfo.IME_ACTION_UNSPECIFIED, null, 0);
    assertEquals("Go", d.label());
    assertEquals(EditorReturnPolicy.Behavior.PERFORM_ACTION, d.behavior());
  }

  @Test
  public void explicitSearchSendDoneNextPreviousActionsArePreserved() {
    int single = InputType.TYPE_CLASS_TEXT;
    assertEquals("Search", EditorReturnPolicy.resolve(single, EditorInfo.IME_ACTION_SEARCH, null, 0).label());
    assertEquals("Send", EditorReturnPolicy.resolve(single, EditorInfo.IME_ACTION_SEND, null, 0).label());
    assertEquals("Done", EditorReturnPolicy.resolve(single, EditorInfo.IME_ACTION_DONE, null, 0).label());
    assertEquals("Next", EditorReturnPolicy.resolve(single, EditorInfo.IME_ACTION_NEXT, null, 0).label());
    assertEquals("Prev", EditorReturnPolicy.resolve(single, EditorInfo.IME_ACTION_PREVIOUS, null, 0).label());
  }

  @Test
  public void customActionLabelFromEditorIsRespected() {
    int single = InputType.TYPE_CLASS_TEXT;
    var d = EditorReturnPolicy.resolve(single, EditorInfo.IME_ACTION_UNSPECIFIED, "Submit", 42);
    assertEquals("Submit", d.label());
    assertEquals(42, d.editorAction());
    assertEquals(EditorReturnPolicy.Behavior.PERFORM_ACTION, d.behavior());
  }

  @Test
  public void multilineEditorInsertsNewlineAndPlainSingleLineSendsEnterKey() {
    int multi = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    var dm = EditorReturnPolicy.resolve(multi, EditorInfo.IME_ACTION_DONE, null, 0);
    assertEquals("", dm.label());
    assertEquals(EditorReturnPolicy.Behavior.INSERT_NEWLINE, dm.behavior());

    int single = InputType.TYPE_CLASS_TEXT;
    var ds = EditorReturnPolicy.resolve(single, EditorInfo.IME_ACTION_UNSPECIFIED, null, 0);
    assertEquals("", ds.label());
    assertEquals(EditorReturnPolicy.Behavior.SEND_ENTER_KEY, ds.behavior());
  }
}
