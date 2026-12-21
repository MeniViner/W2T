# W2T · Android

[הורדת הגרסה החתומה לאנדרואיד](https://github.com/MeniViner/W2T/releases/latest) · [Latest release](https://github.com/MeniViner/W2T/releases/latest)

**W2T** מאפשרת לייבא שיחות שיוצאו מוואטסאפ, לחפש הודעות ולשמור קובצי מדיה לפי תאריכי ההודעות. הקבצים והפתקים נשארים במכשיר. אפשר לשמור גיבוי מוצפן של השיחות והקבצים המצורפים ולשחזר אותו בעזרת הסיסמה שבחרתם.

גרסה 0.0.10 שומרת שיחה מיובאת במכשיר מיד עם הייבוא, גם בלי טלגרם, בלי גיבוי ובלי הפעלה מחדש. ייבוא חוזר של אותו ייצוא מתמזג לאותה שיחה, וייבוא של שיחה אחרת נשאר נפרד. השיחות זמינות מאנדרואיד 11. גרסת הבדיקות הישנה מותקנת בנפרד והמידע שלה אינו עובר אוטומטית.

W2T is an offline personal drive and WhatsApp export reader. Android 8+ supports local files and notes. Android 11+ is required for chats. Imported conversations are readable locally before any media backup. Optional media backup uses a private Telegram channel and only marks media verified after the uploaded bytes match. Date verification depends on the format and destination. Gallery sorting may vary. Portable encrypted backups cover retained chats and attachments only. Keep the passphrase separately.

This repository distributes Android packages. Tags identify distribution records. Each release lists the source revision and package checksum.

W2T is a modified distribution based on [TeleDrive by Mahmud0808 and contributors](https://github.com/Mahmud0808/TeleDrive/tree/e3b41171a21b193bdd3a62cd6b9a1d33edaf0217), licensed under [Apache 2.0](LICENSE). Changes include W2T branding, offline startup, local storage, Hebrew UI, and ChatStamp-based conversation import and export. The bundled Heebo typeface is licensed under the SIL Open Font License 1.1. Its license is included in the APK.

## Development

This repository is the public development home of W2T. The source on main includes work on WhatsApp import, media timestamps and Telegram transcript archives beyond the latest published Android release. Use Releases for signed downloads.

W2T builds on [TeleDrive](https://github.com/Mahmud0808/TeleDrive) by Mahmud0808 and contributors. The project retains the [Apache 2.0 license](LICENSE). Keep credentials, signing material and real conversation exports outside version control. Use synthetic data for tests.

See the [product specification](docs/w2t/W2T-PRODUCT-SPEC.md), [delivery roadmap](docs/w2t/ROADMAP.md) and [contributor instructions](AGENTS.md).
