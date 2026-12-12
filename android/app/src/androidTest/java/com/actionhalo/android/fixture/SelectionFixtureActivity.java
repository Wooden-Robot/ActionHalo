package com.actionhalo.android.fixture;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;

/** Foreign APK activity deliberately needs no runtime supplied only by the target APK. */
public class SelectionFixtureActivity extends Activity {
    public static final String IME_VISIBLE_NODE_EXTRA = "com.actionhalo.android.fixture.IME_VISIBLE";
    public static final String EXTRA_SELECT_ALL = "select_all";
    public static final String EXTRA_TEXT = "fixture_text";
    public static final String EXTRA_MODE = "fixture_mode";
    public static final String EXTRA_RANGE_RACE = "range_race";
    public static final String RACE_STALE_COLLAPSED = "stale_collapsed";
    public static final String RACE_STALE_NONEMPTY = "stale_nonempty";
    public static final String MODE_READONLY = "readonly";
    public static final String MODE_WEB = "web";
    public static final String MODE_COPY_POPUP = "copy_button_popup";
    public static final String MODE_COMMENTS = "comments";
    public static final String MODE_CUSTOM_MENU = "custom_selection_menu";
    public static final String CUSTOM_MENU_TEXT = "中文 🚀 café — selected fragment";
    public static final String MENU_ANCHOR_FRAGMENT = "🚀 café";
    public static final String OTHER_CLIP = "Different clipboard fixture";
    public static final String LONG_PRESS_MESSAGE = "Fixture message with private selection";
    public static final String PRESSED_BUBBLE = "Fixture long-pressed message bubble";
    public static final String SOURCE_COPY_COUNT = "fixture.sourceCopyCount";
    public static final String SAMPLE_TEXT = "Selection fixture: 你好，ActionHalo 🌍";
    public static final String FOCUS_DIALOG_TITLE = "Temporary selection focus fixture";
    public static final String HALO_DETACHED = "com.actionhalo.android.fixture.HALO_DETACHED";
    private EditText editor;
    private ScrollView selectionScrollHost;
    private boolean requestedSelection;
    private int touchDownCount;
    private PopupWindow copyPopup;
    private TextView customSource;
    private FrameLayout pressedBubble;
    private CharSequence focusedPopupSelection;
    private CharSequence privateMessageSelection;
    private int privateMessageStart = -1;
    private int sourceCopyCount;
    private boolean menuClickDeclined;
    private boolean hideMenuMetadata;
    private boolean keepCopyLabel;
    private BroadcastReceiver haloObserver;

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasExtra("tiny_scroll_count") && customSource != null && android.os.Build.VERSION.SDK_INT >= 28) {
            int delta = android.view.ViewConfiguration.get(this).getScaledTouchSlop() / 2;
            for (int i = 0; i < intent.getIntExtra("tiny_scroll_count", 0); i++) {
                AccessibilityEvent scroll = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED);
                scroll.setSource(customSource);
                scroll.setClassName(customSource.getAccessibilityClassName());
                scroll.setPackageName(getPackageName());
                scroll.setEventTime(SystemClock.uptimeMillis());
                scroll.setScrollDeltaY(delta);
                scroll.setScrollY((i + 1) * delta);
                scroll.setMaxScrollY(1000);
                customSource.getParent().requestSendAccessibilityEvent(customSource, scroll);
            }
            return;
        }
        if (customSource != null && intent.hasExtra("native_publication")) {
            String publication = intent.getStringExtra("native_publication");
            customSource.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    int start = info.getTextSelectionStart();
                    int end = info.getTextSelectionEnd();
                    if ("text_without_range".equals(publication)) {
                        info.setTextSelection(-1, -1);
                        return;
                    }
                    info.setText(null);
                    if ("collapsed".equals(publication)) info.setTextSelection(start, start);
                    if ("changed".equals(publication)) info.setTextSelection(start + 1, end);
                    if ("password".equals(publication)) info.setPassword(true);
                }
            });
            return;
        }
        if (editor != null && intent.getBooleanExtra("show_controlled_copy_toolbar", false)) {
            showControlledCopyToolbar(intent.getBooleanExtra("defer_copy_contents", false));
            return;
        }
        if (intent.hasExtra("hide_menu_accessibility") && copyPopup != null) {
            View menu = copyPopup.getContentView();
            if (intent.hasExtra("selection_handle_popup")) {
                TextView handle = new TextView(this);
                handle.setContentDescription("fixture selection handle");
                int size = (int) (24 * getResources().getDisplayMetrics().density);
                PopupWindow sibling = new PopupWindow(handle, size, size, false);
                sibling.setBackgroundDrawable(new ColorDrawable(Color.BLUE));
                sibling.showAtLocation(customSource, intent.getBooleanExtra("selection_handle_popup", false)
                    ? Gravity.CENTER : Gravity.TOP | Gravity.END, 0, 0);
                copyPopup.setOnDismissListener(sibling::dismiss);
            }
            Runnable update = () -> {
                hideMenuMetadata = intent.getBooleanExtra("hide_menu_accessibility", false);
                keepCopyLabel = intent.getBooleanExtra("keep_copy_label", false);
                if (getIntent().hasExtra("source_copy") && !getIntent().getBooleanExtra("silent_menu_visibility", false))
                    menu.findViewWithTag("fixture-copy").setClickable(!hideMenuMetadata);
                if (hideMenuMetadata && "replaced".equals(getIntent().getStringExtra("source_copy"))) {
                    ViewGroup parent = (ViewGroup) customSource.getParent();
                    int index = parent.indexOfChild(customSource);
                    ViewGroup.LayoutParams layout = customSource.getLayoutParams();
                    TextView replacement = new TextView(this);
                    configureText(replacement, customSource.getText().toString());
                    parent.removeView(customSource);
                    customSource = replacement;
                    configurePrivateMessage(replacement);
                    parent.addView(replacement, index, layout);
                }
                if (getIntent().getBooleanExtra("extend_copy_label", false)) {
                    Button copy = menu.findViewWithTag("fixture-copy");
                    copy.setText(hideMenuMetadata ? "复制链接" : "复制");
                }
                if ("extended".equals(getIntent().getStringExtra("copy_description_mode")) ||
                        getIntent().getBooleanExtra("rename_copy", false)) {
                    View copy = menu.findViewWithTag("fixture-copy");
                    copy.setContentDescription(hideMenuMetadata ? "复制链接" : "复制");
                }
                if (!intent.getBooleanExtra("silent_menu_metadata", false)) {
                    // The delegates change the child labels without changing the menu container.
                    // Invalidate the subtree so the service can see both transitions in its cache.
                    AccessibilityEvent change = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
                    change.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE);
                    menu.sendAccessibilityEventUnchecked(change);
                }
            };
            int delay = intent.getIntExtra("menu_metadata_delay_ms", 0);
            if (delay > 0) menu.postDelayed(update, delay); else update.run();
            return;
        }
        if (intent.getBooleanExtra("dismiss_menu", false) && copyPopup != null) {
            copyPopup.dismiss();
            return;
        }
        if (intent.getBooleanExtra("focus_popup", false) && copyPopup != null) {
            if (customSource != null && customSource.getSelectionStart() >= 0 &&
                    customSource.getSelectionEnd() > customSource.getSelectionStart()) {
                focusedPopupSelection = customSource.getText().subSequence(
                    customSource.getSelectionStart(), customSource.getSelectionEnd()).toString();
            }
            copyPopup.setFocusable(true);
            copyPopup.update();
            return;
        }
        if (intent.hasExtra("move_chat_popup_y") && copyPopup != null && copyPopup.isShowing()) {
            copyPopup.update(0, intent.getIntExtra("move_chat_popup_y", 0), -1, -1);
            return;
        }
        if (intent.getBooleanExtra("replace_chat_popup", false) && copyPopup != null && customSource != null) {
            copyPopup.setExitTransition(null);
            copyPopup.dismiss();
            hideMenuMetadata = false;
            copyPopup.showAtLocation(customSource, Gravity.CENTER, 0, intent.getIntExtra("replacement_menu_offset_y", 0));
            return;
        }
        if (intent.hasExtra("custom_text_event") && customSource != null) {
            String kind = intent.getStringExtra("custom_text_event");
            boolean contentOnly = "content".equals(kind);
            if (contentOnly) customSource.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void sendAccessibilityEventUnchecked(View host, AccessibilityEvent event) {
                    if (event.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                        super.sendAccessibilityEventUnchecked(host, event);
                    }
                }
            });
            if ("view".equals(kind) || contentOnly) {
                customSource.setTextKeepState(customSource.getText().toString().replace("中文", "替换"));
            }
            View source = "menu".equals(kind) ? copyPopup.getContentView() : customSource;
            AccessibilityEvent event = AccessibilityEvent.obtain("view".equals(kind)
                ? AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED : AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
            event.setSource(source);
            event.setPackageName(getPackageName());
            event.setClassName(source.getAccessibilityClassName());
            event.setEventTime(SystemClock.uptimeMillis());
            if ("view".equals(kind)) {
                event.setFromIndex(9);
                event.setAddedCount(2);
                event.setRemovedCount(2);
            } else if (!"generic".equals(kind)) event.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT);
            source.getParent().requestSendAccessibilityEvent(source, event);
            return;
        }
        if (intent.hasExtra("custom_selection_start") && customSource != null) {
            int start = intent.getIntExtra("custom_selection_start", 0);
            int end = intent.getIntExtra("custom_selection_end", start);
            if ("late_range".equals(getIntent().getStringExtra("source_copy")) &&
                    !intent.getBooleanExtra("replace_custom_selection_node", false)) {
                // The host reveals its selection after the menu opens, without changing the message.
                privateMessageStart = start;
                privateMessageSelection = customSource.getText().subSequence(start, end);
                if (intent.getBooleanExtra("content_only_range", false)) {
                    AccessibilityEvent change = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
                    change.setSource(customSource);
                    change.setClassName(customSource.getAccessibilityClassName());
                    change.setPackageName(getPackageName());
                    change.setEventTime(SystemClock.uptimeMillis());
                    customSource.getParent().requestSendAccessibilityEvent(customSource, change);
                } else {
                    sendSelectionSnapshot(customSource, start, intent.getIntExtra("reported_end", end));
                    if (intent.getBooleanExtra("adjust_again", false)) customSource.postDelayed(() -> {
                        privateMessageSelection = customSource.getText().subSequence(start, end + 1);
                        sendSelectionSnapshot(customSource, start, end + 1);
                    }, 80);
                }
                return;
            }
            if ("adjusted".equals(getIntent().getStringExtra("source_copy"))) {
                // Publish the new range from the same private message without exposing its text.
                privateMessageStart = start;
                privateMessageSelection = customSource.getText().subSequence(start, end);
                sendSelectionSnapshot(customSource, start, end);
                return;
            }
            if (intent.getBooleanExtra("replace_custom_selection_node", false)) {
                TextView replacement = new TextView(this);
                configureText(replacement, customSource.getText().toString());
                ViewGroup parent = (ViewGroup) customSource.getParent();
                int index = parent.indexOfChild(customSource);
                ViewGroup.LayoutParams params = customSource.getLayoutParams();
                parent.removeView(customSource);
                parent.addView(replacement, index, params);
                customSource = replacement;
            }
            customSource.setTextIsSelectable(true);
            android.text.Selection.setSelection((android.text.Spannable) customSource.getText(), start, end);
            customSource.postDelayed(() -> sendSelectionSnapshot(customSource, start, end), 100);
            return;
        }
        if (intent.getBooleanExtra("unknown_selection_event", false) && customSource != null) {
            AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED);
            event.setSource(customSource);
            event.setFromIndex(-1);
            event.setToIndex(-1);
            customSource.sendAccessibilityEventUnchecked(event);
            return;
        }
        if (intent.hasExtra("native_text_event") && editor != null) {
            String kind = intent.getStringExtra("native_text_event");
            boolean changed = "same_length_change".equals(kind) || "length_change".equals(kind);
            int previousLength = editor.length();
            if (changed) {
                String original = editor.getText().toString();
                editor.setTextKeepState("same_length_change".equals(kind)
                    ? original.replace("Selection", "Different") : original + " changed");
            }
            // Programmatic text setters need not publish TYPE_VIEW_TEXT_CHANGED
            // on every SDK. Deliver the probe after the actual value/range update.
            View source = "other_node".equals(kind) ? editor.getRootView() : editor;
            AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED);
            event.setSource(source);
            event.setPackageName(getPackageName());
            event.setClassName(source.getAccessibilityClassName());
            event.setEventTime(SystemClock.uptimeMillis());
            event.setFromIndex(0);
            event.setAddedCount(editor.length());
            event.setRemovedCount(changed ? previousLength : 0);
            event.setPassword("password_metadata".equals(kind));
            source.getParent().requestSendAccessibilityEvent(source, event);
            return;
        }
        if (intent.getBooleanExtra("scroll_selection", false) && selectionScrollHost != null) {
            selectionScrollHost.scrollBy(0, intent.getIntExtra("scroll_amount", 32));
            return;
        }
        if (intent.getBooleanExtra("new_long_press", false) && customSource != null) {
            customSource.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_LONG_CLICKED);
            return;
        }
        if (intent.getBooleanExtra("repeat_selection_event", false) && editor != null) {
            if (intent.getBooleanExtra("new_long_press", false)) {
                editor.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_LONG_CLICKED);
            }
            sendSelectionSnapshot(editor.getSelectionStart(), editor.getSelectionEnd());
            return;
        }
        if (intent.getBooleanExtra("show_keyboard", false) && editor != null) {
            editor.setShowSoftInputOnFocus(true);
            editor.requestFocus();
            editor.post(() -> getSystemService(InputMethodManager.class)
                .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT));
            return;
        }
        if (intent.getBooleanExtra("cover_selection_menu", false)) {
            android.app.Dialog cover = new android.app.Dialog(this, android.R.style.Theme_Material_Light_NoActionBar);
            cover.setContentView(new FrameLayout(this));
            cover.setOnDismissListener(dialog -> {
                hideMenuMetadata = false;
                copyPopup.getContentView().sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
            });
            cover.show();
            cover.getWindow().setTitle(FOCUS_DIALOG_TITLE);
            return;
        }
        if (!intent.getBooleanExtra("show_focus_dialog", false)) return;
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setMessage(FOCUS_DIALOG_TITLE)
            .setPositiveButton("Close temporary focus fixture", (window, which) -> window.dismiss())
            .create();
        dialog.show();
        dialog.getWindow().setTitle(FOCUS_DIALOG_TITLE);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("ActionHalo selection fixture");
        String mode = getIntent().getStringExtra(EXTRA_MODE);
        if (MODE_CUSTOM_MENU.equals(mode)) {
            boolean recoveringMenu = getIntent().getBooleanExtra("recover_menu_after_overlay", false);
            if (getIntent().getBooleanExtra("labels_depend_on_halo", false) || recoveringMenu) {
                haloObserver = new BroadcastReceiver() {
                    @Override public void onReceive(Context context, Intent intent) {
                        hideMenuMetadata = false;
                        if (getIntent().getBooleanExtra("silent_menu_visibility", false)) return;
                        if (recoveringMenu) copyPopup.getContentView().findViewWithTag("fixture-copy").setClickable(true);
                        // Menu labels return silently while the host announces a status change.
                        customSource.setContentDescription("Chat menu ready");
                    }
                };
                IntentFilter filter = new IntentFilter(HALO_DETACHED);
                int flags = android.os.Build.VERSION.SDK_INT >= 33 ? RECEIVER_EXPORTED : 0;
                registerReceiver(haloObserver, filter, flags);
            }
            TextView title = new TextView(this) {
                @Override protected void onSelectionChanged(int start, int end) {
                    super.onSelectionChanged(start, end);
                    post(() -> publishHandleGeometry(this));
                }
            };
            boolean persistentMenu = getIntent().getBooleanExtra("persistent_selection_menu", false);
            customSource = title;
            configureText(title, "Before — " + CUSTOM_MENU_TEXT + " — after");
            if (getIntent().hasExtra("bubble_selection")) {
                showChatBubbles(title, "sibling".equals(getIntent().getStringExtra("bubble_selection")));
            } else showFixture(title);
            String kind = getIntent().getStringExtra("custom_menu_kind");
            boolean chatMenu = kind != null && kind.startsWith("chat");
            boolean frameworkMenu = "framework".equals(kind);
            boolean menuGeometry = getIntent().getBooleanExtra("menu_geometry", false);
            int rowHeight = getIntent().getIntExtra("menu_row_dp", 72);
            String[] labels = frameworkMenu ? new String[] { "复制" } : "incomplete".equals(kind) ? new String[] { "复制", "转发" } :
                chatMenu ? new String[] { "复制", "转发", "收藏", "删除", "多选",
                "引用", "提醒", "翻译", "搜一搜", "连续朗读" } :
                new String[] { "拨号", "小V写作", "剪切", "复制" };
            if (getIntent().getBooleanExtra("add_copy_link_item", false)) labels[labels.length - 1] = "复制链接";
            GridLayout menu = new GridLayout(this) {
                @Override public void findViewsWithText(ArrayList<View> out, CharSequence text, int flags) {
                    // A source can still paint its buttons while omitting their accessibility search index.
                    if (hideMenuMetadata && !getIntent().getBooleanExtra("keep_menu_text_search", false) &&
                            !(keepCopyLabel && "复制".contentEquals(text))) return;
                    super.findViewsWithText(out, text, flags);
                }
            };
            if (getIntent().getBooleanExtra("silent_menu_visibility", false)) {
                menu.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                menu.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                    @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        if (hideMenuMetadata) info.setVisibleToUser(false);
                    }
                });
            } else if (getIntent().getBooleanExtra("prune_copy_child", false)) {
                menu.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                menu.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                    @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        if (hideMenuMetadata) info.removeChild(menu.findViewWithTag("fixture-copy"));
                    }
                });
            }
            if (frameworkMenu) {
                int toolbar = getResources().getIdentifier("floating_popup_container", "id", "android");
                if (toolbar != 0) menu.setId(toolbar);
                menu.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            }
            boolean dismissibleCopy = getIntent().getBooleanExtra("dismissible_copy_menu", false);
            if (dismissibleCopy) {
                menu.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                menu.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                    @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(view, info);
                        info.setDismissable(true);
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS);
                    }
                    @Override public boolean performAccessibilityAction(View view, int action, Bundle args) {
                        if (action == AccessibilityNodeInfo.ACTION_DISMISS) {
                            title.setContentDescription(title.getContentDescription() + "; dismissed");
                            copyPopup.dismiss();
                            return true;
                        }
                        return super.performAccessibilityAction(view, action, args);
                    }
                });
            }
            int columns = frameworkMenu ? 1 : chatMenu ? 5 : 4;
            menu.setColumnCount(columns);
            float density = getResources().getDisplayMetrics().density;
            for (int index = 0; index < labels.length; index++) {
                String label = labels[index];
                String descriptionMode = "复制".equals(label) ? getIntent().getStringExtra("copy_description_mode") : null;
                View button;
                if ("chat_nested".equals(kind)) {
                    LinearLayout item = new LinearLayout(this) {
                        @Override public void findViewsWithText(ArrayList<View> out, CharSequence text, int flags) {
                            if (hideMenuMetadata && getIntent().getBooleanExtra("child_label_only", false)) return;
                            super.findViewsWithText(out, text, flags);
                        }
                    };
                    TextView text = new TextView(this);
                    text.setText(label);
                    text.setTextSize(12f);
                    text.setGravity(Gravity.CENTER);
                    if (menuGeometry) text.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                        @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                            super.onInitializeAccessibilityNodeInfo(host, info);
                            if (hideMenuMetadata && !("复制".equals(label) && getIntent().getBooleanExtra("child_label_only", false))) {
                                info.setText(null);
                                info.setContentDescription(null);
                            }
                        }
                    });
                    if ("复制".equals(label) && getIntent().getBooleanExtra("copy_icon", false)) {
                        android.widget.ImageView icon = new android.widget.ImageView(this);
                        icon.setImageResource(android.R.drawable.ic_menu_save);
                        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
                        icon.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                                super.onInitializeAccessibilityNodeInfo(host, info);
                                if (hideMenuMetadata && getIntent().getBooleanExtra("conflicting_icon", false))
                                    info.setContentDescription("复制链接");
                            }
                        });
                        item.setOrientation(LinearLayout.VERTICAL);
                        item.addView(icon, new LinearLayout.LayoutParams(-1, (int) (24 * density)));
                    }
                    item.addView(text, new LinearLayout.LayoutParams(-1, -1));
                    button = item;
                } else {
                    Button control = new Button(this) {
                        @Override public void findViewsWithText(ArrayList<View> out, CharSequence text, int flags) {
                            // Distinguish a popup with a missing index from a genuinely
                            // undiscoverable command, including searches on the button itself.
                            if (hideMenuMetadata && !getIntent().getBooleanExtra("keep_menu_text_search", false) &&
                                    !getIntent().getBooleanExtra("keep_button_text_search", false) && !keepCopyLabel) return;
                            super.findViewsWithText(out, text, flags);
                        }
                    };
                    control.setText(descriptionMode == null ? label : "通用");
                    if (descriptionMode != null) control.setContentDescription(label);
                    control.setTextSize(12f);
                    control.setMinWidth(0);
                    control.setPadding(0, 0, 0, 0);
                    button = control;
                }
                if (frameworkMenu && menu.getId() == View.NO_ID) {
                    // Older releases identify the toolbar item instead of its parent.
                    int itemId = getResources().getIdentifier("floating_toolbar_menu_item_text", "id", "android");
                    if (itemId != 0) button.setId(itemId);
                }
                if ("复制".equals(label)) button.setTag("fixture-copy");
                button.setOnClickListener(view -> {
                    if (menuGeometry) title.setContentDescription("menu_action=" + label +
                        (haloObserver == null ? "" : "; readable=" + !hideMenuMetadata));
                    if ("复制".equals(label)) {
                        CharSequence copied = recoveringMenu || "source_refused".equals(getIntent().getStringExtra("source_copy")) ? privateMessageSelection :
                            getIntent().hasExtra("source_copy") ? OTHER_CLIP :
                            focusedPopupSelection != null ? focusedPopupSelection :
                            persistentMenu || customSource.getSelectionStart() >= 0
                            ? customSource.getText().subSequence(customSource.getSelectionStart(), customSource.getSelectionEnd())
                            : CUSTOM_MENU_TEXT;
                        boolean replaceDuringCopy = getIntent().getBooleanExtra("replace_during_copy", false);
                        ClipData clip = ClipData.newPlainText("Custom menu fixture",
                            getIntent().getBooleanExtra("copy_other_text", false) ||
                                getIntent().getBooleanExtra("extend_copy_label", false) && hideMenuMetadata ? OTHER_CLIP : copied);
                        if (getIntent().getBooleanExtra("sensitive_copy", false)) {
                            android.os.PersistableBundle extras = new android.os.PersistableBundle();
                            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                            clip.getDescription().setExtras(extras);
                        }
                        Runnable write = () -> getSystemService(ClipboardManager.class).setPrimaryClip(clip);
                        int delay = getIntent().getIntExtra("copy_delay_ms", 0);
                        if (!getIntent().getBooleanExtra("skip_copy_write", false)) {
                            if (delay > 0) title.postDelayed(write, delay); else write.run();
                        }
                        if (replaceDuringCopy) {
                            copyPopup.setExitTransition(null);
                            copyPopup.dismiss();
                            copyPopup.showAtLocation(title, Gravity.CENTER, 0, getIntent().getIntExtra("replacement_menu_offset_y", 0));
                        } else if (!dismissibleCopy && !getIntent().getBooleanExtra("keep_copy_popup", false)) copyPopup.dismiss();
                    } else if (menuGeometry && !getIntent().getBooleanExtra("keep_chat_menu_open", false)) {
                        copyPopup.dismiss();
                    }
                });
                if (menuGeometry) button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                    @Override public boolean performAccessibilityAction(View host, int action, Bundle args) {
                        if (action == AccessibilityNodeInfo.ACTION_CLICK && "复制".equals(label) &&
                                "menu_refused".equals(getIntent().getStringExtra("source_copy"))) {
                            menuClickDeclined = true;
                            return false;
                        }
                        return super.performAccessibilityAction(host, action, args);
                    }
                    @Override public void sendAccessibilityEvent(View host, int eventType) {
                        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
                                getIntent().getBooleanExtra("mute_menu_click_event", false)) return;
                        super.sendAccessibilityEvent(host, eventType);
                    }
                    @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        if (descriptionMode != null) info.setText(null);
                        if (hideMenuMetadata && !(keepCopyLabel && "复制".equals(label))) {
                            info.setText(null);
                            if (!"pruned".equals(descriptionMode)) info.setContentDescription(null);
                            if ("action".equals(descriptionMode)) {
                                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, label));
                            }
                            if (android.os.Build.VERSION.SDK_INT >= 28 && ("tooltip".equals(descriptionMode) ||
                                    getIntent().getBooleanExtra("stale_copy_hint", false)))
                                info.setTooltipText(label);
                            if (android.os.Build.VERSION.SDK_INT >= 28 && "conflict".equals(descriptionMode))
                                info.setTooltipText("复制链接");
                            if (android.os.Build.VERSION.SDK_INT >= 36 && "supplement".equals(descriptionMode))
                                info.setSupplementalDescription(label);
                            if (getIntent().getBooleanExtra("hide_menu_sibling", false) && "连续朗读".equals(label)) {
                                info.setVisibleToUser(false);
                            }
                        }
                        int[] point = new int[2];
                        host.getLocationOnScreen(point);
                        info.getExtras().putFloat("fixture_menu_touch_x", point[0] + host.getWidth() / 2f);
                        info.getExtras().putFloat("fixture_menu_touch_y", point[1] + host.getHeight() / 2f);
                    }
                });
                if (getIntent().getBooleanExtra("filter_menu_overlay", false)) button.setOnTouchListener((view, event) -> {
                    return (event.getFlags() & (MotionEvent.FLAG_WINDOW_IS_OBSCURED | MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) != 0;
                });
                if ("chat_unsupported".equals(kind)) {
                    button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                        @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                            super.onInitializeAccessibilityNodeInfo(host, info);
                            info.setClassName("fixture.UnsupportedMenuControl");
                        }
                    });
                }
                GridLayout.LayoutParams params = new GridLayout.LayoutParams(
                    GridLayout.spec(index / columns), GridLayout.spec(index % columns, 1f));
                params.width = 0;
                params.height = (int) (rowHeight * density);
                menu.addView(button, params);
            }
            int screenWidth = getResources().getDisplayMetrics().widthPixels;
            View content = menu;
            if ("chat_horizontal".equals(kind)) {
                HorizontalScrollView overflow = new HorizontalScrollView(this);
                menu.setMinimumWidth(screenWidth * 4 / 3);
                overflow.addView(menu);
                content = overflow;
            }
            copyPopup = new PopupWindow(content, screenWidth - (int) (32 * density),
                (int) (((chatMenu ? 2 : 1) * rowHeight + 8) * density), false);
            copyPopup.setBackgroundDrawable(new ColorDrawable(Color.LTGRAY));
            if (persistentMenu) {
                title.setTextIsSelectable(true);
                title.setCustomSelectionActionModeCallback(new android.view.ActionMode.Callback() {
                    @Override public boolean onCreateActionMode(android.view.ActionMode mode, android.view.Menu menu) {
                        menu.clear();
                        title.post(() -> copyPopup.showAtLocation(title, Gravity.CENTER, 0, 0));
                        return true;
                    }
                    @Override public boolean onPrepareActionMode(android.view.ActionMode mode, android.view.Menu menu) {
                        menu.clear();
                        return true;
                    }
                    @Override public boolean onActionItemClicked(android.view.ActionMode mode, android.view.MenuItem item) { return false; }
                    @Override public void onDestroyActionMode(android.view.ActionMode mode) {
                        // The focused popup now owns the chosen fragment and its own dismissal.
                        if (!copyPopup.isFocusable()) copyPopup.dismiss();
                    }
                });
            } else if (getIntent().hasExtra("source_copy")) {
                configurePrivateMessage(customSource);
            } else if (getIntent().hasExtra("menu_anchor")) {
                showAnchoredMenu(title);
            } else title.post(() -> copyPopup.showAtLocation(title, Gravity.CENTER, 0, 0));
            return;
        }
        if (MODE_COPY_POPUP.equals(mode)) {
            TextView title = new TextView(this);
            configureText(title, "Ordinary Copy button popup fixture");
            showFixture(title);
            Button copy = new Button(this);
            copy.setText(android.R.string.copy);
            copy.setOnClickListener(view -> {
                getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText("Ordinary button fixture", "Unexpected ordinary Copy click"));
                copyPopup.dismiss();
            });
            float density = getResources().getDisplayMetrics().density;
            copyPopup = new PopupWindow(copy, (int) (240 * density), (int) (96 * density), false);
            copyPopup.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            title.post(() -> copyPopup.showAtLocation(title, Gravity.CENTER, 0, 0));
            return;
        }
        if (MODE_WEB.equals(mode)) {
            WebView web = new WebView(this);
            web.setId(View.generateViewId());
            // A plain text control exposes its value and selection on the same accessibility node.
            String text = "Selection fixture: Alpha beta gamma delta. 你好，ActionHalo 🌍";
            String content = getIntent().getBooleanExtra("editable_web", false)
                ? "<textarea style='font:inherit;line-height:inherit;padding:0;border:0;width:100%;height:300px'>" + text + "</textarea>"
                : "<p>" + text + "</p>";
            web.loadDataWithBaseURL("https://actionhalo.test/",
                "<!doctype html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'></head>" +
                "<body style='margin:24px;font:26px sans-serif;line-height:1.6'>" +
                content + "</body></html>",
                "text/html", "UTF-8", null);
            showFixture(web);
            return;
        }
        String supplied = getIntent().getStringExtra(EXTRA_TEXT);
        String text = supplied == null ? SAMPLE_TEXT : supplied;
        if (getIntent().getBooleanExtra("multiline_selection", false)) {
            for (int line = 0; line < 10; line++) text += "\nAlpha beta gamma delta";
        }
        if (MODE_READONLY.equals(mode)) {
            TextView readOnly = new TextView(this);
            configureText(readOnly, text);
            readOnly.setTextIsSelectable(true);
            showFixture(readOnly);
            return;
        }
        editor = new EditText(this) {
            @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(info);
                android.view.WindowInsets insets = getRootWindowInsets();
                if (android.os.Build.VERSION.SDK_INT >= 30 && insets != null) {
                    info.getExtras().putBoolean(IME_VISIBLE_NODE_EXTRA,
                        insets.isVisible(android.view.WindowInsets.Type.ime()));
                }
            }

            @Override protected void onSelectionChanged(int start, int end) {
                super.onSelectionChanged(start, end);
                post(() -> publishHandleGeometry(this));
            }
        };
        configureText(editor, text);
        if (getIntent().getBooleanExtra("controlled_copy_toolbar", false)) {
            editor.setCustomSelectionActionModeCallback(new android.view.ActionMode.Callback() {
                @Override public boolean onCreateActionMode(android.view.ActionMode mode, android.view.Menu menu) { menu.clear(); return true; }
                @Override public boolean onPrepareActionMode(android.view.ActionMode mode, android.view.Menu menu) { menu.clear(); return true; }
                @Override public boolean onActionItemClicked(android.view.ActionMode mode, android.view.MenuItem item) { return false; }
                @Override public void onDestroyActionMode(android.view.ActionMode mode) {}
            });
        }
        editor.setContentDescription("Foreign selection fixture; touchDowns=" + touchDownCount);
        editor.setMinLines(3);
        editor.setShowSoftInputOnFocus(false);
        if (getIntent().getBooleanExtra("mute_selection_events", false) ||
                getIntent().getBooleanExtra("hide_character_locations", false)) {
            editor.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    if (getIntent().getBooleanExtra("hide_character_locations", false)) {
                        info.setAvailableExtraData(java.util.Collections.emptyList());
                    }
                }
                @Override public void sendAccessibilityEventUnchecked(View host, AccessibilityEvent event) {
                    if (!getIntent().getBooleanExtra("mute_selection_events", false) ||
                            event.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
                        super.sendAccessibilityEventUnchecked(host, event);
                    }
                }
            });
        }
        showFixture(editor);
        editor.requestFocus();
        if (MODE_COMMENTS.equals(mode)) {
            int panelHeight = getResources().getDisplayMetrics().heightPixels / 3;
            ScrollView comments = new ScrollView(this);
            LinearLayout rows = new LinearLayout(this);
            rows.setOrientation(LinearLayout.VERTICAL);
            comments.addView(rows);
            TextView first = new TextView(this);
            first.setText("Replies");
            rows.addView(first, -1, panelHeight);
            for (String label : new String[] { "复制", "转发", "收藏" }) {
                Button action = new Button(this);
                action.setText(label);
                rows.addView(action);
            }
            copyPopup = new PopupWindow(comments, -1, panelHeight, false);
            copyPopup.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            editor.post(() -> copyPopup.showAtLocation(editor, Gravity.CENTER, 0, 0));
        }
    }

    private void showAnchoredMenu(TextView anchor) {
        String publication = getIntent().getStringExtra("menu_anchor");
        anchor.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        anchor.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(view, info);
                info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY);
                info.setTextSelection(-1, -1);
                if (!hideMenuMetadata) {
                    info.setText(null);
                    return;
                }
                if (!"missing".equals(publication)) {
                    int start = anchor.getText().toString().indexOf(MENU_ANCHOR_FRAGMENT);
                    info.setTextSelection(start, start + MENU_ANCHOR_FRAGMENT.length());
                }
                if ("sensitive".equals(publication)) info.setPassword(true);
            }
        });
        ViewGroup parent = (ViewGroup) anchor.getParent();
        parent.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        parent.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(view, info);
                // Only the dropdown's system anchor can resolve the message node.
                info.removeChild(anchor);
            }
            @Override public boolean onRequestSendAccessibilityEvent(ViewGroup host, View child, AccessibilityEvent event) {
                return event.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED &&
                    event.getEventType() != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED &&
                    super.onRequestSendAccessibilityEvent(host, child, event);
            }
        });
        anchor.setLayoutParams(new FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));
        anchor.post(() -> copyPopup.showAsDropDown(anchor, 16, 0));
    }

    private void showChatBubbles(TextView title, boolean reportSibling) {
        // The container owns the physical long press. Only a child TextView reports a range.
        LinearLayout chat = new LinearLayout(this);
        chat.setOrientation(LinearLayout.VERTICAL);
        pressedBubble = new FrameLayout(this);
        pressedBubble.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        pressedBubble.setContentDescription(PRESSED_BUBBLE);
        title.setContentDescription(LONG_PRESS_MESSAGE);
        pressedBubble.addView(title, -1, -2);
        chat.addView(pressedBubble, -1, -2);
        if (reportSibling) {
            FrameLayout sibling = new FrameLayout(this);
            sibling.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            sibling.setContentDescription("Fixture adjacent message bubble");
            customSource = new TextView(this);
            configureText(customSource, "Before — 中文 🐈 next — another message — after");
            sibling.addView(customSource, -1, -2);
            chat.addView(sibling, -1, -2);
        }
        showFixture(chat);
    }

    private void configurePrivateMessage(TextView view) {
        String mode = getIntent().getStringExtra("source_copy");
        boolean custom = "custom".equals(mode) || "link".equals(mode);
        boolean lateRange = "late_range".equals(mode);
        int copyAction = custom ? 0x7f031100 : AccessibilityNodeInfo.ACTION_COPY;
        if (pressedBubble == null) view.setContentDescription(LONG_PRESS_MESSAGE);
        View pressTarget = pressedBubble == null ? view : pressedBubble;
        pressTarget.setOnLongClickListener(pressed -> {
            String message = view.getText().toString();
            privateMessageSelection = message.substring("Before — ".length(), message.length() - " — after".length());
            if ("adjusted".equals(mode)) privateMessageStart = "Before — ".length();
            view.post(() -> copyPopup.showAtLocation(view, Gravity.CENTER, 0, 0));
            return true;
        });
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setText(lateRange && privateMessageStart >= 0 ? view.getText() : null);
                info.setTextSelection(privateMessageStart, privateMessageStart < 0 ? -1 :
                    privateMessageStart + privateMessageSelection.length());
                info.getExtras().putInt(SOURCE_COPY_COUNT, sourceCopyCount);
                if (privateMessageSelection != null && ("hidden".equals(mode) ||
                    "visible_on_tap".equals(mode) && !hideMenuMetadata)) info.setVisibleToUser(false);
                if (hideMenuMetadata && "sensitive".equals(mode)) info.setPassword(true);
                if ("standard_link".equals(mode)) info.addAction(new AccessibilityNodeInfo.AccessibilityAction(copyAction, "复制链接"));
                else if (custom) info.addAction(new AccessibilityNodeInfo.AccessibilityAction(copyAction,
                    "link".equals(mode) ? "复制链接" : "复制"));
                else if (!lateRange && !"unsupported".equals(mode) && (!"menu_refused".equals(mode) || menuClickDeclined))
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY);
            }
            @Override public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action != copyAction || privateMessageSelection == null || lateRange || "unsupported".equals(mode))
                    return super.performAccessibilityAction(host, action, args);
                sourceCopyCount++;
                if ("source_refused".equals(mode)) return false;
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Message selection", privateMessageSelection));
                copyPopup.dismiss();
                return true;
            }
        });
    }

    private void publishHandleGeometry(TextView view) {
        if (!getIntent().getBooleanExtra("selection_handles", false) || view.getLayout() == null ||
                view.getSelectionStart() < 0 || view.getSelectionEnd() <= view.getSelectionStart()) return;
        android.content.res.TypedArray attributes = getTheme().obtainStyledAttributes(
            new int[] { android.R.attr.textSelectHandleRight });
        android.graphics.drawable.Drawable handle;
        try { handle = attributes.getDrawable(0); } finally { attributes.recycle(); }
        if (handle == null) return;
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        android.text.Layout layout = view.getLayout();
        int end = view.getSelectionEnd();
        int target = Math.min(18, view.length());
        float x = location[0] + view.getTotalPaddingLeft() - view.getScrollX() + layout.getPrimaryHorizontal(end);
        float y = location[1] + view.getTotalPaddingTop() - view.getScrollY() +
            layout.getLineBottom(layout.getLineForOffset(end));
        float shift = layout.getPrimaryHorizontal(target) - layout.getPrimaryHorizontal(end);
        view.setContentDescription("Foreign selection fixture; touchDowns=" + touchDownCount +
            "; handle=" + (x + handle.getIntrinsicWidth() / 4f) + "," + (y + handle.getIntrinsicHeight() / 2f) +
            "; drag=" + shift + "; range_end=" + end);
    }

    private void showControlledCopyToolbar(boolean deferContents) {
        if (copyPopup != null) copyPopup.dismiss();
        FrameLayout contents = new FrameLayout(this);
        contents.setContentDescription("Publish Copy toolbar contents");
        float density = getResources().getDisplayMetrics().density;
        PopupWindow popup = new PopupWindow(contents, (int) (240 * density), (int) (96 * density), false);
        popup.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
        copyPopup = popup;
        Runnable addCopy = () -> {
            contents.setOnClickListener(null);
            contents.setClickable(false);
            Button copy = new Button(this);
            copy.setText(android.R.string.copy);
            copy.setOnClickListener(view -> getSystemService(ClipboardManager.class).setPrimaryClip(
                ClipData.newPlainText("Controlled selection", editor.getText().subSequence(
                    editor.getSelectionStart(), editor.getSelectionEnd()))));
            contents.addView(copy, new FrameLayout.LayoutParams(-1, -1));
        };
        if (deferContents) contents.setOnClickListener(view -> addCopy.run()); else addCopy.run();
        popup.showAtLocation(editor, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, (int) (24 * density));
    }

    @Override protected void onDestroy() {
        if (haloObserver != null) unregisterReceiver(haloObserver);
        if (copyPopup != null) copyPopup.dismiss();
        super.onDestroy();
    }

    private void configureText(TextView view, String text) {
        // Framework TextView requires an ID before it offers ACTION_PROCESS_TEXT.
        view.setId(View.generateViewId());
        view.setText(text);
        view.setTextSize(22f);
        view.setGravity(Gravity.TOP | Gravity.START);
        view.setPadding(32, 32, 32, 32);
    }

    private void showFixture(View child) {
        if (getIntent().getBooleanExtra("scrollable_selection", false)) {
            selectionScrollHost = new ScrollView(this);
            LinearLayout content = new LinearLayout(this);
            content.setOrientation(LinearLayout.VERTICAL);
            content.addView(child, -1, -2);
            content.addView(new View(this), -1, getResources().getDisplayMetrics().heightPixels);
            selectionScrollHost.addView(content);
            child = selectionScrollHost;
        }
        // The target-36 foreign APK is edge-to-edge; keep all selection targets below system UI.
        FrameLayout root = new FrameLayout(this);
        root.setPadding(0, 160, 0, 0);
        if (child instanceof WebView && getIntent().getBooleanExtra("mute_selection_events", false)) {
            root.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public boolean onRequestSendAccessibilityEvent(ViewGroup host, View child, AccessibilityEvent event) {
                    return event.getEventType() != AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED &&
                        super.onRequestSendAccessibilityEvent(host, child, event);
                }
            });
        }
        root.addView(child, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            touchDownCount++;
            if (editor != null) editor.setContentDescription("Foreign selection fixture; touchDowns=" + touchDownCount);
        }
        return super.dispatchTouchEvent(event);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        String race = getIntent().getStringExtra(EXTRA_RANGE_RACE);
        if (editor != null && hasFocus && !requestedSelection && race != null) {
            requestedSelection = true;
            editor.postDelayed(() -> {
                if (isFinishing()) return;
                editor.setSelection(0, 9);
                editor.postDelayed(() -> {
                    if (isFinishing()) return;
                    if (RACE_STALE_COLLAPSED.equals(race)) {
                        // Model a delayed collapsed event while the fresh node still has 0:9.
                        sendSelectionSnapshot(1, 1);
                    } else if (RACE_STALE_NONEMPTY.equals(race)) {
                        // Model the inverse: a stale nonempty event after a real cancellation.
                        editor.setSelection(1, 1);
                        editor.postDelayed(() -> sendSelectionSnapshot(0, 9), 50);
                    }
                }, 75);
            }, 1_100);
            return;
        }
        if (editor != null && hasFocus && !requestedSelection && getIntent().getBooleanExtra(EXTRA_SELECT_ALL, false)) {
            requestedSelection = true;
            editor.postDelayed(() -> {
                if (isFinishing()) return;
                editor.setSelection(0, editor.length());
            }, 300);
        }
    }

    /** Controlled event race through the real framework, without changing the node's selection. */
    private void sendSelectionSnapshot(int start, int end) {
        sendSelectionSnapshot(editor, start, end);
    }

    @SuppressWarnings("deprecation")
    private void sendSelectionSnapshot(TextView source, int start, int end) {
        if (isFinishing() || source.getParent() == null) return;
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED);
        event.setSource(source);
        event.setClassName(source.getAccessibilityClassName());
        event.setPackageName(getPackageName());
        event.setEventTime(SystemClock.uptimeMillis());
        event.setFromIndex(start);
        event.setToIndex(end);
        event.setItemCount(source.length());
        // Parent dispatch preserves the intentionally old event range; initializing a new
        // TextView event would replace it with the current range and erase the experiment.
        source.getParent().requestSendAccessibilityEvent(source, event);
    }
}
