package com.actionhalo.android.fixture;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** Displays the actual incoming URL without loading it or contacting a website. */
public final class SearchResultFixtureActivity extends Activity {
    public static final String RESULT_DESCRIPTION = "Search destination URI";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView result = new TextView(this);
        result.setContentDescription(RESULT_DESCRIPTION);
        result.setText(getIntent().getDataString());
        setContentView(result);
    }
}
