package org.tenshu.mail.mime

/**
 * The names Gmail gives its system labels, upper-cased, in every language Google Takeout writes
 * `X-Gmail-Labels` in: Takeout names them in the account's language, so a German export says
 * `Posteingang`, not `Inbox`.
 *
 * From `labellang.py` of got-your-back (https://github.com/GAM-team/got-your-back), Apache License
 * 2.0, keeping only the labels an import acts on.
 */
internal object GmailSystemLabels {

    val INBOX: Set<String> = setOf(
        "BLWCH DERBYN", "BOSCA ISTEACH", "BOÎTE DE RÉCEPTION", "CAIXA DE ENTRADA", "DORUČENÁ POŠTA",
        "DORUČENÉ", "GAUTIEJI", "GELEN KUTUSU", "GƏLƏNLƏR", "HỘP THƯ ĐẾN", "IBHOKISI LOKUNGENAYO",
        "IESŪTNE", "INBOX", "INDBAKKE", "INKASSIE", "INKORGEN", "INNBOKS", "KIKASHA", "KOTAK MASUK",
        "MESAJE PRIMITE", "ODEBRANE", "PETI MASUK", "POSTA IN ARRIVO", "POSTEINGANG",
        "POSTILAATIKKO", "POSTKAST", "PREJETO", "PRISTIGLA POŠTA", "PÓSTHÓLF", "RECIBIDOS",
        "SAFATA D’ENTRADA", "SARRERA-ONTZIA", "ΕΙΣΕΡΧΌΜΕΝΑ", "ВХ. ПОЩА", "ВХІДНІ", "ВХОДЯЩИЕ",
        "ИРСЭН ИМЭЙЛ", "ПРИМЉЕНЕ", "ՄՈՒՏՔԻ ԱՐԿՂ", "דואר נכנס", "البريد الوارد", "صندوق ورودی",
        "موصول شدہ پیغامات", "इनबक्स", "इनबॉक्स", "ইনবক্স", "ઇનબોકસ", "இன்பாக்ஸ்", "ఇన్‌‌బాక్స్‌",
        "ಇನ್‌ಬಾಕ್ಸ್", "ഇൻബോക്സ്", "එන ලිපි", "กล่องจดหมาย", "ອິນບັອກ", "ဝင်စာ", "የገቢ መልዕክት ሳጥን",
        "ᎧᏁᏌᎢᏱ", "ប្រអប់ទទួល", "ᲨᲔᲛᲝᲡᲣᲚᲔᲑᲘ.", "受信トレイ", "收件匣", "收件箱", "받은편지함",
    )

    val SENT: Set<String> = setOf(
        "BARUA ZILIZOTUMWA", "BIDALITAKO MEZUAK", "CORREIO ENVIADO", "CORREO ENVIADO",
        "E-MAILS ENVIADOS", "ENVIADOS", "ENVIATS", "GESENDET", "GESTUURDE E-POS",
        "GÖNDERILMIŞ POSTALAR", "GÖNDƏRILƏNLƏR", "IMEYILI ETHUNYELWE", "IŠSIŲSTI LAIŠKAI",
        "LÄHETETYT VIESTIT", "MEL DIHANTAR", "MESAJE TRIMISE", "MESSAGES ENVOYÉS",
        "NAIPADALANG SULAT", "NEGESEUON A ANFONWYD", "NOSŪTNE", "ODESLANÁ POŠTA", "ODOSLANÉ",
        "POSLANA POŠTA", "POSLANO", "POSTA INVIATA", "SAADETUD KIRJAD", "SENDT E-POST",
        "SENDTE MAILS", "SENDUR PÓSTUR", "SENT", "SENT MAIL", "SEOLTA", "SKICKAT", "SURAT TERKIRIM",
        "THƯ ĐÃ GỬI", "VERZONDEN BERICHTEN", "WYSŁANE", "ΑΠΕΣΤΑΛΜΈΝΑ", "ИЗПРАТЕНИ",
        "ИЛГЭЭСЭН ИМЭЙЛ", "НАДІСЛАНІ", "ОТПРАВЛЕННЫЕ", "ПОСЛАТЕ", "ՈՒՂԱՐԿՎԱԾ", "דואר יוצא",
        "بريد مرسل", "بھیجے گئے پیغامات", "نامه‌های فرستاده شده", "पठाइएको मेल", "पाठवलेले मेल",
        "भेजी गई मेल", "প্রেরিত মেল", "મોકલેલા મેઇલ", "அனுப்பிய அஞ்சல்", "పంపిన సందేశాలు",
        "ಕಳುಹಿಸಿದ ಮೇಲ್", "അയച്ച മെയിൽ‍", "යැවූ ලිපි", "จดหมายที่ส่งแล้ว", "ຈົດໝາຍທີ່ສົ່ງແລ້ວ",
        "ထွက်စာ", "የተላከ ኢሜይል", "ᏫᎦᏅᏅᎯ ᎪᏪᎸ", "អ៊ីមែល​​បាន​ផ្ញើ", "ᲒᲐᲒᲖᲐᲕᲜᲘᲚᲔᲑᲘ", "寄件備份", "已发邮件",
        "送信済みメール", "보낸편지함",
    )

    val TRASH: Set<String> = setOf(
        "ASBLIK", "BIN", "BIN SBWRIEL", "BRUSCAR", "CAIXA DA PAPELEIRA", "CAIXOTE DO LIXO",
        "CESTINO", "CORBEILLE", "COȘ DE GUNOI", "KOSZ", "KOŠ", "KÔŠ", "LIXEIRA", "MISKASTE",
        "OTPAD", "PAPELERA", "PAPERERA", "PAPIERKORB", "PAPIRKURV", "PAPPERSKORGEN", "PRULLENBAK",
        "PRÜGIKAST", "ROSKAKORI", "RUSL", "SAMPAH", "SMETNJAK", "THÙNG RÁC", "TONG SAMPAH", "TRASH",
        "TUPIO", "UDOTI", "ZABORRONTZIA", "ZIBIL QUTUSU", "ÇÖP KUTUSU", "ŠIUKŠLIADĖŽĖ",
        "ΚΆΔΟΣ ΑΠΟΡΡΙΜΜΆΤΩΝ", "КОРЗИНА", "КОШИК", "КОШЧЕ", "ОТПАД", "ХОГИЙН САВ", "ԱՂԲԱՐԿՂ", "אשפה",
        "المهـملات", "حذف‌شده‌ها", "کوڑے کی ٹوکری", "कूड़ेदान", "रद्दी टोकरी", "वगळलेले", "ট্র্যাশ",
        "ટ્રેશ", "நீக்கப்பட்டவை", "ట్రాష్", "ಅನುಪಯುಕ್ತ", "ട്രാഷ്", "අපද්‍රව්‍ය", "ถังขยะ",
        "ຖັງຂີ້ເຫຍື້ອ", "အမှိုက်ပုံး", "ጣል", "ᎤᏲ", "ធុងសំរាម", "ᲬᲐᲨᲚᲘᲚᲔᲑᲘ", "ゴミ箱", "垃圾桶", "已删除邮件",
        "휴지통",
    )

    val SPAM: Set<String> = setOf(
        "BARUA TAKA", "CORREU BROSSA", "E-BOST SOTHACH", "MĒSTULES", "NEŽELJENA POŠTA", "POURRIEL",
        "ROSKAPOSTI", "RUSLPÓSTUR", "RÄMPSPOST", "SKRÄPPOST", "SPAM", "SPAMA", "STROOIPOS",
        "SØPPELPOST", "TURSCAR", "UGAXEKILE", "VSILJENA POŠTA", "ŠLAMŠTAS", "ΑΝΕΠΙΘΎΜΗΤΑ",
        "НЕПОЖЕЉНЕ", "СПАМ", "ՍՊԱՄ", "ספאם", "الرسائل غير المرغوب فيها", "سپام", "هرزنامه",
        "अनचाहा", "स्पॅम", "स्प्याम", "স্প্যাম", "સ્પામ", "ஸ்பேம்", "స్పామ్", "ಸ್ಪ್ಯಾಮ್", "സ്പാം",
        "අයාචිත තැපෑල", "จดหมายขยะ", "ສະແປມ", "စပမ်း", "አይፈለጌ መልዕክት", "ᎤᏲᎢ", "ᲡᲞᲐᲛᲘ",
        "​សារ​ឥត​បានការ", "垃圾邮件", "垃圾郵件", "迷惑メール", "스팸함",
    )

    /** Gmail's Drafts: a message the user wrote and had not sent when the export was made. */
    val DRAFTS: Set<String> = setOf(
        "BORRADORES", "BOZZE", "BROUILLONS", "CONCEPTEN", "DRAF", "DRAFFT", "DRAFTS", "DRÉACHTAÍ",
        "DRÖG", "ENTWÜRFE", "ESBORRANYS", "JUODRAŠČIAI", "KLADDER", "KONCEPTY", "KONSEPTE",
        "LUONNOKSET", "MELNRAKSTI", "MESAJE NEFINALIZATE", "MGA DRAFT", "MUSTANDID",
        "OKUNGAPHELELE", "OSNUTKI", "QARALAMALAR", "RASCUNHOS", "RASIMU", "ROZPÍSANÉ SPRÁVY",
        "SKICE", "TASLAKLAR", "THƯ NHÁP", "UTKAST", "WERSJE ROBOCZE", "ZIRRIBORROAK", "ΠΡΌΧΕΙΡΑ",
        "НЕДОВРШЕНЕ", "НООРГУУД", "ЧЕРНЕТКИ", "ЧЕРНОВИ", "ЧЕРНОВИКИ", "ՍԵՒԱԳՐԵՐ", "טיוטות",
        "مسودّات", "مسودہ س", "پیش‌نویس‌ها", "अधूरा ईमेल", "ड्राफ्ट", "मसुदे", "ড্রাফ্ট",
        "ડ્રાફ્ટ્સ", "வரைவுகள்", "చిత్తుప్రతులు", "ಡ್ರಾಫ್ಟ್‌ಗಳು", "ഡ്രാഫ്‌റ്റുകൾ‍", "කටු සටහන්",
        "ร่างจดหมาย", "ສະບັບຮ່າງ", "မူကြမ်းများ", "ረቂቆች", "ᎢᎬᏱ ᎪᏪᎸᏅ", "សេចក្ដី​ព្រាង", "ᲛᲝᲜᲐᲮᲐᲖᲔᲑᲘ",
        "下書き", "草稿", "임시보관함",
    )

    /**
     * ⚠ English only: the source above names no translation of it, so a message from an export in
     * another language imports read, as it did before Gmail's unread state was kept.
     */
    val UNREAD: Set<String> = setOf("UNREAD")

    val STARRED: Set<String> = setOf(
        "AR ZVAIGZNĪTI", "BERBINTANG", "COM ESTRELA", "DESTACADOS", "DIBINTANGKAN", "FAVORIS",
        "GESTER", "IZARDUNAK", "LE RÉILTÍN", "MARCADO CON ESTRELA", "MARKIERT", "MAY-BITUIN",
        "MESAJE IMPORTANTE", "MET STER", "MISSATGES DESTACATS", "OKUNENKANYEZI",
        "OZNACZONE GWIAZDKĄ", "PAŽYMĖTI ŽVAIGŽDUTE", "S HVIEZDIČKOU", "S HVĚZDIČKOU",
        "SA ZVJEZDICOM", "SERENNOG", "SPECIALI", "STARRED", "STJERNEMARKEREDE", "STJERNEMERKET",
        "STJÄRNMÄRKTA", "STJÖRNUMERKT", "SUIVIS", "THƯ GẮN DẤU SAO", "TÄHDELLÄ MERKITYT", "TÄRNIGA",
        "ULDUZLU", "YILDIZLI", "Z ZVEZDICO", "ZENYE NYOTA", "ΜΕ ΑΣΤΈΡΙ", "ІЗ ЗІРОЧКОЮ", "ОДТОЙ",
        "ПОМЕЧЕННЫЕ", "СА ЗВЕЗДИЦОМ", "СЪС ЗВЕЗДА", "ԱՍՏՂԱՆՇՎԱԾ", "מסומן בכוכב",
        "الرسائل المميزة بنجمة", "ستاره‌دار", "ستارے کے نشان والے", "तारांकित", "ताराङ्कित",
        "स्टार के निशान वाला", "তারকাচিহ্নিত", "તારાંકિત", "நட்சத்திரமிட்டது", "నక్షత్రం గుర్తుతో",
        "ನಕ್ಷತ್ರ ಹಾಕಿದ", "നക്ഷത്രമിട്ടവ", "තරු ලකුණු කළ", "ติดดาว", "ຕິດດາວ", "စတားတပ်ထားသော",
        "ኮከብ የተደረገባቸው", "ᏃᏈᏏ ᎪᏪᎳᏅᎯ", "បានដាក់ផ្កាយ", "ᲕᲐᲠᲡᲙᲕᲚᲐᲕᲘᲐᲜᲘ", "スター付き", "已加星标", "已加星號",
        "별표편지함",
    )
}
