package anomaly.hex.android.keyboard;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

/**
 * Pure-Java policy deciding the Return/Enter key label and submit behavior from EditorInfo.
 * Ensures single-line URL bars, web inputs, search boxes, and custom-action editors show a
 * clear submit label ("Go", "Search", "Send", "Done", "Next") and submit instead of inserting
 * a literal newline.
 */
final class EditorReturnPolicy {
  enum Behavior { PERFORM_ACTION, SEND_ENTER_KEY, INSERT_NEWLINE }

  record Decision(String label, int editorAction, Behavior behavior) {
    boolean hasActionLabel() {
      return label != null && !label.isEmpty();
    }
  }

  private EditorReturnPolicy() {}

  static Decision resolve(EditorInfo info) {
    if (info == null) {
      return new Decision("", EditorInfo.IME_ACTION_NONE, Behavior.INSERT_NEWLINE);
    }
    return resolve(info.inputType, info.imeOptions, info.actionLabel, info.actionId);
  }

  static Decision resolve(int inputType, int imeOptions, CharSequence customActionLabel, int customActionId) {
    int cls = inputType & InputType.TYPE_MASK_CLASS;
    int variation = inputType & InputType.TYPE_MASK_VARIATION;
    boolean isText = cls == InputType.TYPE_CLASS_TEXT;
    boolean isRaw = cls == InputType.TYPE_NULL;
    boolean isUri = isText && variation == InputType.TYPE_TEXT_VARIATION_URI;
    boolean isWebEdit = isText && variation == InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
    boolean isWebSubmit = isText && (variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
        || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD);
    boolean isMultiline = isText && (inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0;
    boolean noEnterAction = (imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;
    int maskedAction = imeOptions & EditorInfo.IME_MASK_ACTION;

    // 1. Explicit NO_ENTER_ACTION: respect the editor's request for a plain return key.
    if (noEnterAction) {
      if (isUri) {
        return new Decision("Go", EditorInfo.IME_ACTION_GO, Behavior.SEND_ENTER_KEY);
      }
      return new Decision("", EditorInfo.IME_ACTION_NONE,
          isMultiline ? Behavior.INSERT_NEWLINE : Behavior.SEND_ENTER_KEY);
    }

    // 2. Multiline text fields (excluding URL bars) insert newlines on Return.
    if (isMultiline && !isUri) {
      return new Decision("", EditorInfo.IME_ACTION_NONE, Behavior.INSERT_NEWLINE);
    }

    // 3. Respect explicit custom actionLabel + actionId from the editor (e.g. "Go", "Search", "Post").
    if (customActionLabel != null) {
      String trimmed = customActionLabel.toString().trim();
      if (!trimmed.isEmpty() && trimmed.length() <= 10) {
        int id = customActionId > 0 ? customActionId
            : (maskedAction > EditorInfo.IME_ACTION_NONE ? maskedAction : EditorInfo.IME_ACTION_GO);
        return new Decision(trimmed, id, Behavior.PERFORM_ACTION);
      }
    }

    // 4. Standard IME actions requested by the editor.
    String standard = standardLabel(maskedAction);
    if (!standard.isEmpty()) {
      return new Decision(standard, maskedAction, Behavior.PERFORM_ACTION);
    }

    // 5. Raw/terminal input with no explicit action sends KEYCODE_ENTER.
    if (isRaw) {
      return new Decision("", EditorInfo.IME_ACTION_NONE, Behavior.SEND_ENTER_KEY);
    }

    // 6. Browser URL bars & single-line web inputs with UNSPECIFIED/NONE action: treat as Go/submit.
    if (isUri || isWebEdit || isWebSubmit) {
      return new Decision("Go", EditorInfo.IME_ACTION_GO, Behavior.PERFORM_ACTION);
    }

    // 7. Other single-line fields without an explicit action: send Enter key (never literal "\n").
    return new Decision("", EditorInfo.IME_ACTION_NONE, Behavior.SEND_ENTER_KEY);
  }

  private static String standardLabel(int maskedAction) {
    return switch (maskedAction) {
      case EditorInfo.IME_ACTION_DONE -> "Done";
      case EditorInfo.IME_ACTION_SEARCH -> "Search";
      case EditorInfo.IME_ACTION_SEND -> "Send";
      case EditorInfo.IME_ACTION_GO -> "Go";
      case EditorInfo.IME_ACTION_NEXT -> "Next";
      case EditorInfo.IME_ACTION_PREVIOUS -> "Prev";
      default -> "";
    };
  }
}
