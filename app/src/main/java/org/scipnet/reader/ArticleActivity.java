package org.scipnet.reader;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toolbar;

public final class ArticleActivity extends Activity {
    private static final String EXTRA_ARTICLE = "org.scipnet.reader.ARTICLE";

    static Intent intent(Context context, Article article) {
        return new Intent(context, ArticleActivity.class).putExtra(EXTRA_ARTICLE, article.name());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String articleName = getIntent().getStringExtra(EXTRA_ARTICLE);
        Article article;
        try {
            article = Article.valueOf(articleName == null ? "" : articleName);
        } catch (IllegalArgumentException ignored) {
            finish();
            return;
        }

        setTitle(article.title);
        setContentView(R.layout.reader);
        ScreenInsets.applyTo(findViewById(R.id.screen));

        Toolbar toolbar = findViewById(R.id.reader_toolbar);
        toolbar.setNavigationOnClickListener(view -> finish());
        ((TextView) findViewById(R.id.article_number)).setText(article.number);
        ((TextView) findViewById(R.id.article_title)).setText(article.title);
        ((TextView) findViewById(R.id.article_summary)).setText(article.summary);
        ((TextView) findViewById(R.id.article_body)).setText(article.body);
    }
}
