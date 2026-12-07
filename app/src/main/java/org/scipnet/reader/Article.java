package org.scipnet.reader;

enum Article {
    BORROWED_HOUR(R.string.hour_id, R.string.hour_title, R.string.hour_summary, R.string.hour_body),
    ECHOES(R.string.echoes_id, R.string.echoes_title, R.string.echoes_summary, R.string.echoes_body);

    final int number;
    final int title;
    final int summary;
    final int body;

    Article(int number, int title, int summary, int body) {
        this.number = number;
        this.title = title;
        this.summary = summary;
        this.body = body;
    }
}
