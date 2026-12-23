# Notifications — user-facing copy (TR + EN)

Single source for every place where the apps, the website and the store
listings talk about notifications: why they are off by default, what the
user is told before turning them on, and what the notification says. Keep
the tone warm, honest and confident, never preachy. When the text changes
here, update the string catalogs (iOS `Localizable.xcstrings`; the Android
texts are generated from them) and the website (`relay/app/content`).

What is said here must stay true to PROTOCOL.md §4.8, §5.4 and §9. The
14-day value comes from PROTOCOL.md §4.10. If either changes, change it
here too.

The rule behind all of it: **notifications are off until the user turns
them on, the app says what that shows to whom before it happens, and the
notification itself only ever says "Yeni mesaj var" / "New message".**

---

## 1. Onboarding screen (shown once, before account creation)

### TR

**Bildirimler kapalı gelir. Bilerek.**

us2us sen istemedikçe bildirim göndermez. Unuttuğumuz için değil,
gizliliğin için.

Telefonlardaki bildirimler Apple ve Google'ın sunucularından geçer. Mesajın
içeriği gizli olsa bile, telefonunun hangi uygulamadan, ne zaman bildirim
aldığını onlar görür. Bu izi bırakıp bırakmamak senin kararın olsun istedik.

- **Mesajların uygulamayı açtığında gelir.** Açık olduğu sürece her şey
  anında akar.
- **Hiçbir mesaj kaybolmaz.** Sen uygulamayı açana kadar mesajlar şifreli
  olarak 14 gün bekler.
- **Sen açmadıkça Apple ve Google'a haber gitmez.** Bildirimler kapalıyken
  ne zaman mesaj aldığını onlar öğrenemez.
- **İstersen açarsın.** Ayarlar › Bildirimler'den. Açmadan önce neyin
  görünür olacağını söyleriz; bildirimde yalnızca "Yeni mesaj var" yazar.

[ Anladım ]

<small>Bildirim açmadan önemli bir şey bekliyorsan karşı tarafa "us2us'a bak" demen yeterli.</small>

### EN

**Notifications start off. On purpose.**

us2us sends you no notifications unless you ask for them. We didn't forget
them; we left the choice to you, for your privacy.

Phone notifications travel through Apple's and Google's servers. Even when
the content is hidden, they can see which app notified your phone, and
when. Whether to leave that trace should be your decision.

- **Your messages arrive when you open the app.** While it's open,
  everything flows instantly.
- **Nothing gets lost.** Messages wait for you, encrypted, for up to 14 days
  until you open the app.
- **Apple and Google hear nothing unless you say so.** While notifications
  are off, they can't learn when you get messages.
- **You can turn them on.** In Settings › Notifications. We tell you first
  what becomes visible; the notification only ever says "New message".

[ Got it ]

<small>Notifications off and waiting for something important? Just tell them "check us2us".</small>

### In the apps (screen 1.2)

The welcome page has room for a two-line title and four lines of text
above the four message states, so the apps carry this short form:

| Where | TR | EN |
|---|---|---|
| Title | Bildirim yok. Sen açmadıkça. | Off until you say so. |
| Text | Bildirimler Apple ve Google'ın sunucularından geçer ve iz bırakır; bu yüzden kapalı gelir, istersen Ayarlar'dan açarsın. Mesajlarının durumunu her an açıkça görürsün: | Notifications pass through Apple's and Google's servers and leave a trace, so they start off; you can turn them on in Settings. You always see where your messages are: |
| Text (Android) | Bildirimler Google'ın sunucularından geçer ve iz bırakır; bu yüzden kapalı gelir, istersen Ayarlar'dan açarsın. Mesajlarının durumunu her an açıkça görürsün: | Notifications pass through Google's servers and leave a trace, so they start off; you can turn them on in Settings. You always see where your messages are: |
| Empty lock-screen card | bildirim yok | no notifications |

---

## 2. Settings → Notifications

| Where | TR | EN |
|---|---|---|
| Screen title | Bildirimler | Notifications |
| Row in Settings › Privacy, with its state | Bildirimler · Açık / Kapalı | Notifications · On / Off |
| Switch | Yeni mesaj bildirimi | New message notification |
| Under the switch, off | Kapalı. Mesajların uygulamayı açtığında gelir; Apple'a ve Google'a hiçbir şey bildirilmez. | Off. Your messages arrive when you open the app; Apple and Google are told nothing. |
| Under the switch, on | Açık. Uygulama kapalıyken yeni mesaj gelince yalnızca "Yeni mesaj var" yazan tek bir bildirim alırsın; uygulamayı açana kadar ikincisi gelmez. | On. When a message arrives while the app is closed you get a single notification that says only "New message", and no other until you open the app. |
| Link to the explanation | Bildirimler neden kapalı geliyor? | Why do notifications start off? |
| Link to what is visible, while on | Bildirim açıkken kim ne görür? | Who sees what while they're on? |
| Footnote, while on | Eski sürüm kullanan kişilerinin mesajları, onlar uygulamayı güncelleyene kadar bildirim göndermez. Mesaj istekleri ve topluluk mesajları da bildirim göndermez. | Messages from contacts on an older version don't notify until they update the app. Neither do message requests or community messages. |
| Footnote, after a restore or transfer | Bildirimler bu telefonda kapalı. Bu ayar hesabınla birlikte taşınmaz. | Notifications are off on this phone. The setting doesn't move with your account. |
| Explanation sheet: title | Neden kapalı geliyor? | Why they start off |
| Explanation sheet: label above the three steps | Bildirimler kapalıyken | While notifications are off |

### "Bildirimler neden kapalı geliyor?" — TR

Bir uygulamanın sana bildirim gönderebilmesi için Apple'a (iPhone) ya da
Google'a (Android) haber vermesi gerekir: "Bu telefona bir bildirim var."
Bildirimin içi boş olsa bile bu haber, senin bu uygulamayı kullandığını ve
ne zaman bildirim aldığını bu şirketlerin kayıtlarına geçirir. Ayrıca bizim
sunucumuzun da hangi hesabın hangi telefona ait olduğunu bilmesini gerektirir.

Bildirimler kapalıyken bu zincir hiç yoktur:

1. Sen uygulamayı açtığında telefonun bizim sunucuya bağlanır.
2. Seni bekleyen şifreli mesajları alır ve sunucudan hemen sildirir.
3. Uygulamayı kapattığında bağlantı da kapanır. Arada kimseye haber gitmez.

Bedeli şu: uygulama kapalıyken yeni mesaj geldiğini göremezsin. Bunu
istemiyorsan bildirimleri açabilirsin; açmadan önce neyin değişeceğini tek
tek gösteririz.

### "Why do notifications start off?" — EN

To send you a notification, an app has to tell Apple (iPhone) or Google
(Android): "there's a notification for this phone." Even if the
notification itself is empty, that puts on record that you use the app and
when you are notified. It also forces the app's server to know which
account belongs to which phone.

While notifications are off, us2us doesn't have that chain at all:

1. When you open the app, your phone connects to our server.
2. It picks up the encrypted messages waiting for you, and they are deleted
   from the server right away.
3. When you close the app, the connection closes too. Nobody else is told
   anything.

The trade-off: while the app is closed, you won't see that a message
arrived. If you'd rather know, you can turn notifications on; we show you
exactly what changes before you do.

---

## 3. Before notifications are turned on (sheet; also shown by "Who sees what")

The sheet is the only way to turn notifications on. It comes before the
operating system's permission question. The "Google" line differs by
platform, because an iPhone's notification also passes through Apple.

In the apps the sheet's bar says "Bildirimleri açmadan önce" / "Before you
turn them on"; opened from "Who sees what" it says "Kim ne görür" / "Who
sees what", has no buttons, and its first lines are "Bildirimler açıkken
neyin, kime göründüğü burada yazıyor." / "This is what is visible, and to
whom, while notifications are on." Under "What the notification says" the
sheet draws the notification itself, as the lock screen shows it: the
app's icon, "Yeni mesaj var" / "New message" and "şimdi" / "now".

### TR

**Bildirimleri açmadan önce**

Bildirim açmak, gizliliğinden küçük bir ödün vermek demek. Neyin
değişeceğini bil, sonra karar ver.

**Bildirimde ne yazar**

Yalnızca "Yeni mesaj var". Kimin yazdığı, ne yazdığı ya da kaç mesaj olduğu
hiçbir zaman yazmaz. Uygulamayı açana kadar kaç mesaj gelirse gelsin tek
bildirim alırsın.

**Kim ne görür**

- *(iPhone)* **Apple ve Google:** Bildirim, Google'ın Firebase servisinden
  ve Apple'ın bildirim servisinden geçer. İkisi de bu telefonda us2us
  olduğunu ve telefonuna ne zaman bildirim ulaştığını görür; kimin yazdığını
  ve ne yazdığını göremez.
- *(Android)* **Google:** Bildirim, Google'ın Firebase servisinden geçer.
  Google bu telefonda us2us olduğunu ve telefonuna ne zaman bildirim
  ulaştığını görür; kimin yazdığını ve ne yazdığını göremez.
- **us2us sunucusu:** Bu telefonun bildirim adresini hesabınla birlikte
  saklar ve sana gelen zarflardan hangilerinin mesaj olduğunu öğrenir.
  İçeriği ve göndereni yine göremez.
- **Kişilerin:** Uygulamaları bildirim açtığını öğrenir ve sana gönderdikleri
  mesajları buna göre işaretler.

**Değişmeyenler**

Mesajların uçtan uca şifreli kalır. Bildirime dokununca uygulama yine gizli
kodunla açılır. Mesaj istekleri ve topluluk mesajları bildirim göndermez.

**Vazgeçersen**

Bildirimleri istediğin zaman kapatabilirsin; bildirim adresin sunucumuzdan
hemen silinir.

[ Bildirimleri aç ]   [ Şimdi değil ]

### EN

**Before you turn notifications on**

Turning notifications on gives up a little of your privacy. Here is exactly
what changes, so you can decide.

**What the notification says**

Only "New message". Never who wrote, what they wrote, or how many messages
there are. Until you open the app you get a single notification, however
many messages arrive.

**Who sees what**

- *(iPhone)* **Apple and Google:** The notification travels through
  Google's Firebase service and Apple's push service. Both can see that
  this phone has us2us and when a notification reaches it. They can't see
  who wrote or what.
- *(Android)* **Google:** The notification travels through Google's
  Firebase service. Google can see that this phone has us2us and when a
  notification reaches it. It can't see who wrote or what.
- **The us2us server:** It stores this phone's notification address with
  your account, and learns which of the envelopes sent to you are messages.
  It still can't see their content or who sent them.
- **Your contacts:** Their apps learn that you have notifications on, and
  mark the messages they send you accordingly.

**What doesn't change**

Your messages stay end-to-end encrypted. Tapping the notification opens the
app behind your secret code, as always. Message requests and community
messages don't notify.

**If you change your mind**

You can turn notifications off at any time; your notification address is
deleted from our server right away.

[ Turn notifications on ]   [ Not now ]

---

## 4. The notification

| What | Key (iOS / Android) | TR | EN |
|---|---|---|---|
| Body | `push.new_message` / `push_new_message` | Yeni mesaj var | New message |
| Android channel name | `push_channel_name` | Mesajlar | Messages |
| Android channel description | `push_channel_description` | Yeni mesaj geldiğinde haber verir. İçerik göstermez. | Tells you when a new message arrives. Never shows content. |

The title is the app's name, set by the system. There is no sender, no
preview, no count and no badge number.

The sound is the app's own, the same on both platforms: a small, soft
bubble rising and a smaller one after it, under half a second
(`ios/design/sounds/generate.py` writes `new_message.caf` for
iOS and `res/raw/new_message.wav` for Android). On Android it is the sound
of the channel "Mesajlar", which the user can change in the phone's
settings; on an iPhone the phone's own switches silence it.

---

## 5. Turning on and off: states

| Where | TR | EN |
|---|---|---|
| While turning on | Bildirimler açılıyor… | Turning notifications on… |
| Turned on | Bildirimler açık. Uygulama kapalıyken yeni mesaj gelince haber alırsın. | Notifications are on. You'll be told when a message arrives while the app is closed. |
| Permission refused in the phone's settings | Telefonun us2us için bildirim izni kapalı. Bildirim almak için telefonun ayarlarından izin ver. | Notifications are blocked for us2us in your phone's settings. Allow them there to get notifications. |
| Button to the phone's settings | Ayarları aç | Open Settings |
| No Google Play services (Android) | Bu telefonda Google Play hizmetleri yok; bildirimler onsuz çalışmaz. Mesajların uygulamayı açtığında gelmeye devam eder. | This phone has no Google Play services, and notifications can't work without them. Your messages still arrive when you open the app. |
| Could not be turned on (no connection, server error) | Bildirimler şu an açılamadı. Bağlantını kontrol edip yeniden dene. | Couldn't turn notifications on right now. Check your connection and try again. |
| The relay offers none | Bu sunucu bildirim sunmuyor. | This server doesn't offer notifications. |
| A build without a Firebase project | Bu sürümde bildirimler kullanılamıyor. | Notifications aren't available in this build. |
| Turn off: question | Bildirimler kapatılsın mı? | Turn notifications off? |
| Turn off: explanation | Bildirim adresin sunucumuzdan silinir. Mesajların uygulamayı açtığında gelir. | Your notification address is deleted from our server. Your messages arrive when you open the app. |
| Turn off: buttons | Kapat · Vazgeç | Turn off · Cancel |
| Turned off | Bildirimler kapalı. | Notifications are off. |
| Could not be turned off (no connection) | Bildirimler kapatılamadı. Bağlantını kontrol edip yeniden dene. | Couldn't turn notifications off. Check your connection and try again. |

---

## 6. Message status (sender side)

| State | TR | EN |
|---|---|---|
| Sent, waiting | Gönderildi · Alıcı uygulamayı açınca iletilecek | Sent · Will be delivered when they open the app |
| Delivered | İletildi | Delivered |
| Read (optional) | Okundu | Read |
| Expired | İletilemedi · 14 gün içinde açılmadı | Not delivered · Not opened within 14 days |

Info sheet when tapping "Gönderildi" / "Sent":

- **TR:** Mesajın, alıcı uygulamayı açtığı an iletilir. Bildirimleri
  kapalıysa geldiğini ancak uygulamayı açınca görür. O zamana kadar mesaj
  şifreli olarak en fazla 14 gün bekler.
- **EN:** Your message is delivered the moment they open the app. If their
  notifications are off, they only see it once they do. Until then it
  waits, encrypted, for up to 14 days.

---

## 7. Small hints

| Where | TR | EN |
|---|---|---|
| Chat list footer | Uygulama açıkken mesajların anında gelir. | Messages arrive instantly while the app is open. |
| After reconnecting (banner) | 3 yeni mesaj alındı | 3 new messages received |
| Message-request intro | İlk mesajın, karşı taraf uygulamayı açtığında ona ulaşır. | Your first message reaches them when they open the app. |

---

## 8. Website (us2us.app)

Landing page:

| Where | TR | EN |
|---|---|---|
| Hero and description | us2us iki kişi arasında kurulan özel bir hat. Telefon numarası istemez, sen açmadıkça bildirim göndermez; istersen sessiz kalan sohbetleri iz bırakmadan siler. | us2us is a private line between two people. It never asks for your phone number, sends no notifications unless you turn them on, and, if you want, erases quiet conversations without a trace. |
| Fact | Bildirimler kapalı gelir | Notifications off by default |
| Number | 0 izinsiz bildirim · Bildirimler kapalı gelir. Açarsan yalnızca “Yeni mesaj var” yazar. | 0 notifications by default · They stay off until you turn them on, and then say only “New message”. |
| Section eyebrow | Bildirimler kapalı gelir | Notifications off by default |
| Section title | Bildirim senin kararın. | Notifications are your call. |
| Section intro | Bildirimler Apple ve Google sunucularından geçer; bu yüzden us2us’ta kapalı gelir ve mesajlar uygulama açıkken alınır. İstersen açarsın: kilit ekranında yalnızca “Yeni mesaj var” yazar, kimden geldiği ve ne yazdığı görünmez. Her mesajın durumunu ise hep görürsün. | Notifications pass through Apple’s and Google’s servers, so on us2us they start switched off and messages arrive while the app is open. Turn them on if you like: the lock screen says only “New message”, never who wrote or what. Either way, you can see each message’s status. |

### FAQ, TR — "us2us’ta bildirimler neden kapalı geliyor?"

Çünkü bildirimler Apple ve Google’ın sunucularından geçer ve hangi
uygulamanın, hangi telefona, ne zaman bildirim gönderdiğini onlara bildirir.
Bu yüzden us2us’ta bildirimler siz açmadıkça kapalıdır: mesajlar sadece
uygulama açıkken, doğrudan kör sunucumuz üzerinden alınır ve Apple’a ve
Google’a hiçbir şey bildirilmez. Sunucumuz bir zarfın hangi hesaba gittiğini
yalnızca onu tutarken bilir, ne zaman teslim edildiğini de teslim ederken
görür; ikisini de kayda geçirmez ve telefonunuz teslimi onaylar onaylamaz
zarfı siler. Mesajlar, siz uygulamayı açana kadar şifreli olarak en fazla 14
gün bekler. Önemli bir şey bekliyorsanız karşı tarafa “us2us’a bak” demeniz
yeterli; isterseniz bildirimleri de açabilirsiniz.

### FAQ, TR — "Bildirimleri açarsam ne değişir?"

Bildirimleri Ayarlar › Bildirimler’den açabilirsiniz; uygulama, açmadan önce
neyin değişeceğini gösterir. Açtığınızda, uygulama kapalıyken yeni bir mesaj
geldiğinde yalnızca “Yeni mesaj var” yazan tek bir bildirim alırsınız: kimin
yazdığı, ne yazdığı ya da kaç mesaj olduğu yazmaz ve uygulamayı açana kadar
ikinci bir bildirim gelmez. Karşılığında şunlar görünür olur: Google
(iPhone’da ayrıca Apple) bu telefonda us2us olduğunu ve telefonunuza ne
zaman bildirim ulaştığını görür; sunucumuz telefonunuzun bildirim adresini
hesabınızla birlikte saklar ve size gelen zarflardan hangilerinin mesaj
olduğunu öğrenir; kişilerinizin uygulamaları bildirim açtığınızı öğrenir.
Mesajlarınızın içeriğini ve kimden geldiğini yine kimse göremez.
Bildirimleri kapattığınızda adres sunucumuzdan hemen silinir.

### FAQ, EN — "Why are notifications off by default on us2us?"

Because notifications travel through Apple’s and Google’s servers and tell
them which app notified which phone, and when. So on us2us they stay off
unless you turn them on: messages are fetched only while the app is open,
directly from our blind relay, and Apple and Google are told nothing. Our
relay knows which account an envelope is for only while it holds it, and
sees when it is delivered only while delivering it; it logs neither, and
deletes the envelope as soon as your phone confirms delivery. Messages wait
for you, encrypted, for up to 14 days. Waiting for something important? Just
tell them “check us2us”, or turn notifications on.

### FAQ, EN — "What changes if I turn notifications on?"

You can turn them on in Settings › Notifications; the app shows what changes
before you do. Once they are on, a message that arrives while the app is
closed brings a single notification that says only “New message”: never who
wrote, what they wrote or how many messages there are, and no second one
until you open the app. In return, this becomes visible: Google (and, on an
iPhone, Apple) can see that this phone has us2us and when a notification
reaches it; our relay stores your phone’s notification address with your
account and learns which of the envelopes sent to you are messages; your
contacts’ apps learn that you have notifications on. Nobody can see what
your messages say or who they are from. When you turn notifications off,
the address is deleted from our relay right away.

---

## 9. Store listing paragraph

- **TR:** Bildirimler kapalı gelir, bilerek. Sen açmadıkça us2us, Apple’ın
  ve Google’ın bildirim sunucularını hiç kullanmaz; kimin ne zaman mesaj
  aldığı onlara bildirilmez ve mesajların uygulamayı açtığında gelir.
  İstersen bildirimleri açabilirsin: bildirimde yalnızca “Yeni mesaj var”
  yazar; kimden geldiği ya da ne yazdığı hiçbir zaman görünmez.
- **EN:** Notifications start off, on purpose. Unless you turn them on,
  us2us never uses Apple’s or Google’s push servers, so they are never told
  who receives messages or when, and your messages arrive when you open the
  app. If you want notifications, switch them on: they only ever say “New
  message”, never who wrote or what.
