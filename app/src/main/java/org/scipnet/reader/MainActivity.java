package org.scipnet.reader;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.archive);
        ScreenInsets.applyTo(findViewById(R.id.screen));

        LinearLayout list = findViewById(R.id.articles);
        for (Article article : Article.values()) {
            View card = getLayoutInflater().inflate(R.layout.article_card, list, false);
            ((TextView) card.findViewById(R.id.article_number)).setText(article.number);
            ((TextView) card.findViewById(R.id.article_title)).setText(article.title);
            ((TextView) card.findViewById(R.id.article_summary)).setText(article.summary);
            card.setOnClickListener(view -> startActivity(ArticleActivity.intent(this, article)));
            list.addView(card);
        }
    }
}
