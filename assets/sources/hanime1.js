/*
 * Hanime1 — HTML site behind Cloudflare. All requests run inside the in-app browser engine
 * (network.mode = "browser") so they carry a real browser fingerprint and clearance cookies.
 * - Search: /search?query=&genre=&sort=&tags[]=&broad=&date=&duration=&page=
 * - Watch page: title, artist, views/date, caption, tags, <source size> list, series playlist.
 * - /download?v= lists extra qualities (data-url). Video URLs carry a short-lived `secure` token,
 *   so they are always resolved right before playback / download.
 */
(function () {
  // Tag groups, date and duration mirror the original /search form (tags[], broad, date, duration).
  const tagGroups = [
    ['tagAttribute', '影片属性', ['無碼', 'AI解碼', '中文字幕', '中文配音', '同人作品', '斷面圖', 'ASMR', '4K', '60FPS']],
    ['tagRelation', '人物关系', ['近親', '姐', '妹', '母', '女兒', '師生', '情侶', '青梅竹馬', '同事']],
    ['tagRole', '角色设定', ['JK', '處女', '御姐', '熟女', '人妻', '女教師', '男教師', '女醫生', '女病人', '護士', 'OL', '女警', '大小姐', '偶像', '女僕', '巫女', '魔女', '修女', '風俗娘', '公主', '女忍者', '女戰士', '女騎士', '魔法少女', '異種族', '天使', '妖精', '魔物娘', '魅魔', '吸血鬼', '女鬼', '獸娘', '福瑞', '乳牛', '機械娘', '碧池', '痴女', '雌小鬼', '不良少女', '傲嬌', '病嬌', '無口', '無表情', '眼神死', '正太', '偽娘', '扶他']],
    ['tagLook', '外貌身材', ['短髮', '馬尾', '雙馬尾', '丸子頭', '巨乳', '大屁股', '貧乳', '乳環', '舌環', '黑皮膚', '曬痕', '眼鏡娘', '獸耳', '尖耳朵', '異色瞳', '美人痣', '肌肉女', '白虎', '陰毛', '腋毛', '大屌', '黑屌', '著衣', '水手服', '體操服', '泳裝', '比基尼', '死庫水', '和服', '兔女郎', '圍裙', '啦啦隊', '絲襪', '吊襪帶', '熱褲', '迷你裙', '性感內衣', '緊身衣', '丁字褲', '高跟鞋', '睡衣', '婚紗', '旗袍', '古裝', '哥德', '口罩', '刺青', '淫紋', '身體寫字']],
    ['tagPlace', '情境场所', ['校園', '教室', '圖書館', '保健室', '體育倉庫', '游泳池', '愛情賓館', '醫院', '辦公室', '浴室', '窗邊', '公共廁所', '公眾場合', '戶外野戰', '電車', '車震', '遊艇', '露營帳篷', '電影院', '健身房', '沙灘', '溫泉', '夜店', '監獄', '教堂']],
    ['tagStory', '故事剧情', ['純愛', '戀愛喜劇', '後宮', '十指緊扣', '剪刀手', '開大車', 'NTR', '精神控制', '藥物', '痴漢', '阿嘿顏', '哭泣', '精神崩潰', '獵奇', 'BDSM', '綑綁', '眼罩', '項圈', '調教', '異物插入', '尋歡洞', '肉便器', '性奴隸', '胃凸', '強制', '輪姦', '凌辱', '監禁', '性暴力', '逆強制', '女王樣', '榨精', '母女丼', '姐妹丼', '出軌', '醉酒', '攝影', '睡眠姦', '機械姦', '蟲姦', '性轉換', '百合', '耽美', '時間停止', '異世界', '怪獸', '哥布林', '世界末日']],
    ['tagPosition', '性交体位', ['手交', '看護手交', '指交', '玩乳頭', '吸乳頭', '乳交', '乳頭交', '肛交', '雙洞齊下', '腳交', '素股', '拳交', '3P', '群交', '口交', '跪舔', '深喉嚨', '口爆', '吞精', '舔蛋蛋', '舔穴', '69', '自慰', '腋交', '舔腋下', '髮交', '舔耳朵', '舔腳', '內射', '外射', '顏射', '潮吹', '懷孕', '噴奶', '放尿', '排便', '騎乘位', '背後位', '側面位', '顏面騎乘', '火車便當', '一字馬', '性玩具', '飛機杯', '跳蛋', '毒龍鑽', '觸手', '獸交', '頸手枷', '扯頭髮', '掐脖子', '壓頭', '打屁股', '臀浪', '肉棒打臉', '陰道外翻', '男乳首責', '接吻', '舌吻', 'POV']],
  ];
  const years = [];
  for (let y = new Date().getFullYear(); y >= 1990; y--) years.push({ value: `${y} 年`, label: String(y) });
const browseFilters = [
    {
      key: 'genre',
      label: '类型',
      default: '全部', // searches span every genre; the setting only shapes the browse tabs
      values: [{ value: '@setting', label: '跟随设置' }].concat(
        ['全部', '裏番', '泡麵番', 'Motion Anime', '3DCG', '2.5D', '2D動畫', 'AI生成', 'MMD', 'Cosplay'].map((g) => ({
          value: g,
          label: g,
        }))
      ),
    },
    {
      key: 'sort',
      label: '排序',
      default: '',
      values: [
        { value: '', label: '相关度' },
        { value: '最新上市', label: '最新上市' },
        { value: '最新上傳', label: '最新上传' },
        { value: '本日排行', label: '今日热门' },
        { value: '本週排行', label: '本周热门' },
        { value: '本月排行', label: '本月热门' },
        { value: '觀看次數', label: '观看最多' },
        { value: '讚好比例', label: '好评最多' },
        { value: '時長最長', label: '时长最长' },
      ],
    },
    ...tagGroups.map(([key, label, tags]) => ({ key, label, type: 'multi', default: [], values: tags.map((t) => ({ value: t, label: t })) })),
    { key: 'broad', label: '标签满足任意一个即可', type: 'switch', default: false },
    {
      key: 'date',
      label: '发布时间',
      default: '',
      values: [
        { value: '', label: '全部' },
        { value: '過去 24 小時', label: '过去 24 小时' },
        { value: '過去 2 天', label: '过去 2 天' },
        { value: '過去 1 週', label: '过去 1 周' },
        { value: '過去 1 個月', label: '过去 1 个月' },
        { value: '過去 3 個月', label: '过去 3 个月' },
        { value: '過去 1 年', label: '过去 1 年' },
      ].concat(years),
    },
    {
      key: 'month',
      label: '月份',
      default: '',
      dependsOn: ['date'],
      values: [{ value: '', label: '全部' }].concat(Array.from({ length: 12 }, (_, i) => ({ value: `${i + 1} 月`, label: `${i + 1}` }))),
    },
    {
      key: 'duration',
      label: '时长',
      default: '',
      values: [
        { value: '', label: '全部' },
        { value: '1 分鐘 +', label: '1 分钟以上' },
        { value: '5 分鐘 +', label: '5 分钟以上' },
        { value: '10 分鐘 +', label: '10 分钟以上' },
        { value: '20 分鐘 +', label: '20 分钟以上' },
        { value: '30 分鐘 +', label: '30 分钟以上' },
        { value: '60 分鐘 +', label: '60 分钟以上' },
        { value: '0 - 10 分鐘', label: '10 分钟以内' },
        { value: '0 - 20 分鐘', label: '20 分钟以内' },
      ],
    },
  ];
Park.register({
  i18n: {
    "zh-Hant": {"1 分钟以上": "1 分鐘以上", "10 分钟以上": "10 分鐘以上", "10 分钟以内": "10 分鐘以內", "20 分钟以上": "20 分鐘以上", "20 分钟以内": "20 分鐘以內", "2D動畫": "2D動畫", "30 分钟以上": "30 分鐘以上", "5 分钟以上": "5 分鐘以上", "60 分钟以上": "60 分鐘以上", "AI生成": "AI生成", "Hanime1 影片 {value0} 不存在或需要登录": "Hanime1 影片 {value0} 不存在或需要登入", "Hanime1 返回 HTTP {value0}": "Hanime1 返回 HTTP {value0}", "人物关系": "人物關係", "发布时间": "發布時間", "外貌身材": "外貌身材", "好评最多": "好評最多", "影片属性": "影片屬性", "性交体位": "性交體位", "情境场所": "情境場所", "故事剧情": "故事劇情", "时长最长": "時長最長", "時長最長": "時長最長", "最新上传": "最新上傳", "最新上傳": "最新上傳", "月份": "月份", "本日排行": "本日排行", "本月排行": "本月排行", "本週排行": "本週排行", "标签满足任意一个即可": "標籤符合任一即可", "没有找到可用的视频源（可能需要登录）": "沒有找到可用的影片源（可能需要登入）", "泡麵番": "泡麵番", "相关度": "相關度", "裏番": "裡番", "觀看次數": "觀看次數", "观看最多": "觀看最多", "讚好比例": "讚好比例", "过去 1 个月": "過去 1 個月", "过去 1 周": "過去 1 週", "过去 1 年": "過去 1 年", "过去 2 天": "過去 2 天", "过去 24 小时": "過去 24 小時", "过去 3 个月": "過去 3 個月", "里番、泡面番与 3D 动画，支持多清晰度在线播放与下载": "裡番、泡麵番與 3D 動畫，支援多清晰度線上播放與下載", "默认类型": "預設型別"},
    "ja": {"1 分钟以上": "1分以上", "10 分钟以上": "10分以上", "10 分钟以内": "10分以内", "20 分钟以上": "20分以上", "20 分钟以内": "20分以内", "2D動畫": "2Dアニメーション", "30 分钟以上": "30分以上", "5 分钟以上": "5分以上", "60 分钟以上": "60分以上", "AI生成": "AIの生成", "Hanime1 影片 {value0} 不存在或需要登录": "Hanime1 ビデオ {value0} が存在しないか、ログインが必要です", "Hanime1 返回 HTTP {value0}": "Hanime1はHTTP {value0}を返す", "人物关系": "人物関係", "发布时间": "公開日", "外貌身材": "外見・体型", "好评最多": "最も好意的なコメント", "影片属性": "動画属性", "性交体位": "体位", "情境场所": "シチュエーション・場所", "故事剧情": "ストーリー", "时长最长": "最長持続時間", "時長最長": "最長持続時間", "最新上传": "最新のアップロード", "最新上傳": "最新のアップロード", "月份": "月", "本日排行": "今日のランキング", "本月排行": "今月のランキング", "本週排行": "今週のランキング", "标签满足任意一个即可": "いずれかのタグに一致", "没有找到可用的视频源（可能需要登录）": "利用可能なビデオ ソースが見つかりません (ログインが必要な場合があります)", "泡麵番": "即席麺", "相关度": "関連性", "裏番": "リパン", "觀看次數": "ビュー数", "观看最多": "最も閲覧されている", "讚好比例": "いいね比率", "过去 1 个月": "過去1か月", "过去 1 周": "過去1週間", "过去 1 年": "過去1年", "过去 2 天": "過去2日", "过去 24 小时": "過去24時間", "过去 3 个月": "過去3か月", "里番、泡面番与 3D 动画，支持多清晰度在线播放与下载": "Ripa、インスタントラーメン、3Dアニメーションはマルチ解像度のオンライン再生とダウンロードをサポート", "默认类型": "デフォルトタイプ"},
    "ko": {"1 分钟以上": "1분 이상", "10 分钟以上": "10분 이상", "10 分钟以内": "10분 이내", "20 分钟以上": "20분 이상", "20 分钟以内": "20분 이내", "2D動畫": "2D 애니메이션", "30 分钟以上": "30분 이상", "5 分钟以上": "5분 이상", "60 分钟以上": "60분 이상", "AI生成": "AI 생성", "Hanime1 影片 {value0} 不存在或需要登录": "Hanime1 비디오 {value0}가 존재하지 않거나 로그인이 필요합니다", "Hanime1 返回 HTTP {value0}": "Hanime1은 HTTP {value0}를 반환합니다.", "人物关系": "인물 관계", "发布时间": "공개일", "外貌身材": "외모·체형", "好评最多": "가장 긍정적인 리뷰", "影片属性": "영상 속성", "性交体位": "체위", "情境场所": "상황·장소", "故事剧情": "스토리", "时长最长": "가장 긴 기간", "時長最長": "가장 긴 기간", "最新上传": "최신 업로드", "最新上傳": "최신 업로드", "月份": "월", "本日排行": "오늘의 순위", "本月排行": "이번달 순위", "本週排行": "이번주 순위", "标签满足任意一个即可": "태그 중 하나라도 일치", "没有找到可用的视频源（可能需要登录）": "사용 가능한 비디오 소스를 찾을 수 없습니다(로그인이 필요할 수 있음)", "泡麵番": "인스턴트 국수", "相关度": "관련성", "裏番": "리판", "觀看次數": "조회수", "观看最多": "가장 많이 본", "讚好比例": "좋아요 비율", "过去 1 个月": "지난 1개월", "过去 1 周": "지난 1주", "过去 1 年": "지난 1년", "过去 2 天": "지난 2일", "过去 24 小时": "지난 24시간", "过去 3 个月": "지난 3개월", "里番、泡面番与 3D 动画，支持多清晰度在线播放与下载": "리반(Riban), 라면, 3D 애니메이션, 다중화질 온라인 재생 및 다운로드 지원", "默认类型": "기본 유형"},
    "en": {"1 分钟以上": "1 min or longer", "10 分钟以上": "10 min or longer", "10 分钟以内": "Up to 10 min", "20 分钟以上": "20 min or longer", "20 分钟以内": "Up to 20 min", "2D動畫": "2D animation", "30 分钟以上": "30 min or longer", "5 分钟以上": "5 min or longer", "60 分钟以上": "60 min or longer", "AI生成": "AI generation", "Hanime1 影片 {value0} 不存在或需要登录": "Hanime1 video {value0} does not exist or requires login", "Hanime1 返回 HTTP {value0}": "Hanime1 returns HTTP {value0}", "人物关系": "Relationships", "发布时间": "Release date", "外貌身材": "Appearance", "好评最多": "Most favorable comments", "影片属性": "Video attributes", "性交体位": "Positions", "情境场所": "Setting", "故事剧情": "Story", "时长最长": "The longest duration", "時長最長": "The longest duration", "最新上传": "Latest upload", "最新上傳": "Latest upload", "月份": "Month", "本日排行": "Today's ranking", "本月排行": "This month's ranking", "本週排行": "This week's ranking", "标签满足任意一个即可": "Match any selected tag", "没有找到可用的视频源（可能需要登录）": "No available video source found (may require login)", "泡麵番": "Instant noodles", "相关度": "Relevance", "裏番": "Ripan", "觀看次數": "Number of views", "观看最多": "Most viewed", "讚好比例": "Like ratio", "过去 1 个月": "Past month", "过去 1 周": "Past week", "过去 1 年": "Past year", "过去 2 天": "Past 2 days", "过去 24 小时": "Past 24 hours", "过去 3 个月": "Past 3 months", "里番、泡面番与 3D 动画，支持多清晰度在线播放与下载": "Ripa, instant noodles and 3D animation support multi-definition online playback and downloading", "默认类型": "Default type"},
    "es": {"1 分钟以上": "1 min o más", "10 分钟以上": "10 min o más", "10 分钟以内": "Hasta 10 min", "20 分钟以上": "20 min o más", "20 分钟以内": "Hasta 20 min", "2D動畫": "Animación 2D", "30 分钟以上": "30 min o más", "5 分钟以上": "5 min o más", "60 分钟以上": "60 min o más", "AI生成": "Generación de IA", "Hanime1 影片 {value0} 不存在或需要登录": "El vídeo de Hanime1 {value0} no existe o requiere iniciar sesión", "Hanime1 返回 HTTP {value0}": "Hanime1 devuelve HTTP {value0}", "人物关系": "Relaciones", "发布时间": "Fecha de publicación", "外貌身材": "Apariencia", "好评最多": "Comentarios más favorables", "影片属性": "Atributos del vídeo", "性交体位": "Posturas", "情境场所": "Escenario", "故事剧情": "Historia", "时长最长": "La duración más larga", "時長最長": "La duración más larga", "最新上传": "Última carga", "最新上傳": "Última carga", "月份": "Mes", "本日排行": "Clasificación de hoy", "本月排行": "Clasificación de este mes", "本週排行": "Clasificación de esta semana", "标签满足任意一个即可": "Coincidir con cualquier etiqueta", "没有找到可用的视频源（可能需要登录）": "No se encontró ninguna fuente de vídeo disponible (puede ser necesario iniciar sesión)", "泡麵番": "Fideos instantáneos", "相关度": "Relevancia", "裏番": "Ripán", "觀看次數": "Número de vistas", "观看最多": "Más vistos", "讚好比例": "Proporción similar", "过去 1 个月": "Último mes", "过去 1 周": "Última semana", "过去 1 年": "Último año", "过去 2 天": "Últimos 2 días", "过去 24 小时": "Últimas 24 horas", "过去 3 个月": "Últimos 3 meses", "里番、泡面番与 3D 动画，支持多清晰度在线播放与下载": "Ripa, fideos instantáneos y animación 3D admiten reproducción y descarga en línea multidefinición", "默认类型": "Tipo predeterminado"},
    "ru": {"1 分钟以上": "От 1 мин", "10 分钟以上": "От 10 мин", "10 分钟以内": "До 10 мин", "20 分钟以上": "От 20 мин", "20 分钟以内": "До 20 мин", "2D動畫": "2D-анимация", "30 分钟以上": "От 30 мин", "5 分钟以上": "От 5 мин", "60 分钟以上": "От 60 мин", "AI生成": "Генерация ИИ", "Hanime1 影片 {value0} 不存在或需要登录": "Видео Hanime1 {value0} не существует или требует входа в систему", "Hanime1 返回 HTTP {value0}": "Hanime1 возвращает HTTP {value0}", "人物关系": "Отношения", "发布时间": "Дата выхода", "外貌身材": "Внешность", "好评最多": "Самые положительные комментарии", "影片属性": "Свойства видео", "性交体位": "Позы", "情境场所": "Место действия", "故事剧情": "Сюжет", "时长最长": "Самая большая продолжительность", "時長最長": "Самая продолжительная продолжительность", "最新上传": "Последняя загрузка", "最新上傳": "Последняя загрузка", "月份": "Месяц", "本日排行": "Сегодняшний рейтинг", "本月排行": "Рейтинг этого месяца", "本週排行": "Рейтинг этой недели", "标签满足任意一个即可": "Совпадение с любым тегом", "没有找到可用的视频源（可能需要登录）": "Доступный источник видео не найден (может потребоваться вход в систему)", "泡麵番": "Лапша быстрого приготовления", "相关度": "Актуальность", "裏番": "Рипан", "觀看次數": "Количество просмотров", "观看最多": "Самые просматриваемые", "讚好比例": "Подобное соотношение", "过去 1 个月": "За месяц", "过去 1 周": "За неделю", "过去 1 年": "За год", "过去 2 天": "За 2 дня", "过去 24 小时": "За 24 часа", "过去 3 个月": "За 3 месяца", "里番、泡面番与 3D 动画，支持多清晰度在线播放与下载": "Рипа, лапша быстрого приготовления и 3D-анимация поддерживают онлайн-воспроизведение и загрузку с несколькими разрешениями.", "默认类型": "Тип по умолчанию"},
    "ar": {"1 分钟以上": "دقيقة واحدة أو أكثر", "10 分钟以上": "10 دقائق أو أكثر", "10 分钟以内": "حتى 10 دقائق", "20 分钟以上": "20 دقيقة أو أكثر", "20 分钟以内": "حتى 20 دقيقة", "2D動畫": "الرسوم المتحركة ثنائية الأبعاد", "30 分钟以上": "30 دقيقة أو أكثر", "5 分钟以上": "5 دقائق أو أكثر", "60 分钟以上": "60 دقيقة أو أكثر", "AI生成": "جيل الذكاء الاصطناعي", "Hanime1 影片 {value0} 不存在或需要登录": "فيديو Hanime1 {value0} غير موجود أو يتطلب تسجيل الدخول", "Hanime1 返回 HTTP {value0}": "Hanime1 يُرجع HTTP {value0}", "人物关系": "العلاقات", "发布时间": "تاريخ النشر", "外貌身材": "المظهر", "好评最多": "التعليقات الأكثر إيجابية", "影片属性": "خصائص الفيديو", "性交体位": "الأوضاع", "情境场所": "المكان", "故事剧情": "القصة", "时长最长": "أطول مدة", "時長最長": "أطول مدة", "最新上传": "آخر تحميل", "最新上傳": "آخر تحميل", "月份": "الشهر", "本日排行": "ترتيب اليوم", "本月排行": "ترتيب هذا الشهر", "本週排行": "ترتيب هذا الأسبوع", "标签满足任意一个即可": "مطابقة أي وسم محدد", "没有找到可用的视频源（可能需要登录）": "لم يتم العثور على مصدر فيديو متاح (قد يتطلب تسجيل الدخول)", "泡麵番": "المكرونة سريعة التحضير", "相关度": "الصلة", "裏番": "ريبان", "觀看次數": "عدد المشاهدات", "观看最多": "الأكثر مشاهدة", "讚好比例": "نسبة الإعجاب", "过去 1 个月": "آخر شهر", "过去 1 周": "آخر أسبوع", "过去 1 年": "آخر سنة", "过去 2 天": "آخر يومين", "过去 24 小时": "آخر 24 ساعة", "过去 3 个月": "آخر 3 أشهر", "里番、泡面番与 3D 动画，支持多清晰度在线播放与下载": "تدعم Ripa والمعكرونة سريعة التحضير والرسوم المتحركة ثلاثية الأبعاد التشغيل والتنزيل عبر الإنترنت متعدد التعريفات", "默认类型": "النوع الافتراضي"},
  },
  key: 'hanime1',
  name: 'Hanime1',
  version: '0.0.16', minAppVersion: '0.13.6',
  type: 'video',
  category: 'anime',
  color: '#E5355F',
  icon: 'https://hanime1.me/favicon.ico',
  description: '里番、泡面番与 3D 动画，支持多清晰度在线播放与下载',
  homepage: 'https://hanime1.me',
  language: 'zh',
  linkPatterns: ['hanime1\\.(?:me|com)/watch\\?v=(\\d+)'],
  idPattern: '^(\\d{1,8})$',
  idExample: '408297',
  imageHeaders: { Referer: 'https://hanime1.me/' },
  network: { mode: 'browser', origin: 'https://hanime1.me', vpnHint: true },
  media: { mode: 'native', scope: 'session', origin: 'https://hanime1.me' },

  settings: [
    {
      key: 'genre',
      type: 'select',
      label: '默认类型',
      default: '裏番',
      options: ['全部', '裏番', '泡麵番', 'Motion Anime', '3DCG', '2.5D', '2D動畫', 'AI生成', 'MMD', 'Cosplay'].map((g) => ({
        value: g,
        label: g,
      })),
    },
    {
      key: 'quality',
      type: 'select',
      label: '默认清晰度',
      default: '1080',
      options: [
        { value: '1080', label: '1080P' },
        { value: '720', label: '720P' },
        { value: '480', label: '480P' },
      ],
    },
  ],

  rankings: [{ key: 'ranking', label: '排行榜', category: 'anime', metric: '站内热度', feed: 'ranking' }],
  defaultFeed: 'ranking',
  feeds: [
    {key: 'category', label: '分类', directory: {option: 'genre', mode: 'page'}, options: browseFilters.filter(option => option.type !== 'number')},
    { key: 'latest', label: '最新上市' },
    {
      key: 'ranking',
      label: '排行榜',
      options: [
        {
          key: 'period',
          label: '周期',
          default: '本週排行',
          values: [
            { value: '本日排行', label: '日榜' },
            { value: '本週排行', label: '周榜' },
            { value: '本月排行', label: '月榜' },
            { value: '觀看次數', label: '总榜' },
          ],
        },
      ],
    },
    { key: 'uploads', label: '最新上传' },
  ],

  searchHint: '搜索作品名、标签或作者',
  searchFilters: browseFilters,
  BASE: 'https://hanime1.me',

  genre(value) {
    const g = value === '@setting' || value === undefined ? this.config.genre : value;
    return g === '全部' ? '' : g || '';
  },

  async getDoc(path, params) {
    const res = await this.http.get(this.BASE + path, { params });
    if (res.status === 404) throw Park.error('NOT_FOUND', '影片不存在');
    if (!res.ok) throw Park.error('HTTP', 'Hanime1 返回 HTTP {value0}', { params: {value0: res.status}, status: res.status });
    return Park.html.parse(res.body);
  },

  watchId(href) {
    try {
      const url = new URL(href, this.BASE);
      const id = url.searchParams.get('v');
      return !url.username && !url.password && url.origin === this.BASE && url.pathname === '/watch' && /^\d{1,8}$/.test(id) ? id : '';
    } catch (_) { return ''; }
  },

  parseCards(doc, playlist = false) {
    const items = [], seen = new Set(), titles = new Map();
    if (playlist) {
      for (const link of doc.querySelectorAll('a[href*="watch?"]')) {
        const id = this.watchId(link.getAttribute('href'));
        if (id && !link.querySelector('img') && Park.html.text(link)) titles.set(id, Park.html.text(link));
      }
    }
    const selector = 'div[class^="horizontal-card"], div[class^="video-item-container"], .playlist-hover-wrap[data-href], a[href*="watch?"]';
    for (const card of doc.querySelectorAll(selector)) {
      const href = card.getAttribute('data-href') || card.getAttribute('href') ||
        card.querySelector('a[href*="watch?"]')?.getAttribute('href');
      const id = this.watchId(href);
      if (!id || seen.has(id)) continue;
      const img = card.querySelector('img.main-thumb, img[class^="main-thumb"]') || card.querySelector('img');
      if (!img) continue;
      let cover = '';
      for (const attr of ['data-src', 'data-original', 'src']) {
        const raw = img.getAttribute(attr)?.trim();
        if (!raw) continue;
        try {
          const url = new URL(raw, this.BASE);
          if (Park.url.parse(url.href, this.BASE, [url.hostname])) { cover = url.href; break; }
        } catch (_) { /* Try the next image attribute. */ }
      }
      const container = card.closest('.home-rows-videos-div, .video-card-inner, .card-mobile-panel') || card;
      const titleSelector = '.home-rows-videos-title, .card-mobile-title, h4.video-title, .title';
      const title = titles.get(id) || Park.html.text(card.querySelector(titleSelector) || container.querySelector(titleSelector)) ||
        card.getAttribute('title') || img.getAttribute('alt') || img.getAttribute('title') || (playlist ? '#' + id : '');
      if (!cover || !title.trim()) continue;
      const duration = Park.html.text(container.querySelector('.card-mobile-duration, .duration, div[class^="duration"]'));
      const portrait = /\/image\/cover\//.test(cover) || !!card.closest('.home-rows-videos-wrapper');
      seen.add(id);
      items.push({id, title: title.trim(), cover, coverAspect: portrait ? 268 / 394 : 16 / 9,
        duration: /(?:\d+:)?\d{1,2}:\d{2}/.exec(duration)?.[0] || ''});
    }
    return items;
  },

  maxPage(doc) {
    let max = 0;
    const skipInput = doc.querySelector('input#skip-page-input');
    if (skipInput) {
      const oninput = skipInput.getAttribute('oninput') || '';
      const m = /validateNumberInput\s*\(\s*this\s*,\s*\d+\s*,\s*(\d+)\s*\)/.exec(oninput);
      if (m) max = Math.max(max, Number(m[1]));
      const maxAttr = Number(skipInput.getAttribute('max'));
      if (Number.isInteger(maxAttr) && maxAttr > 0) max = Math.max(max, maxAttr);
    }
    for (const a of doc.querySelectorAll('a.page-link, ul.pagination a[href]')) {
      const m = /[?&]page=(\d+)/.exec(a.getAttribute('href') || '');
      if (m) max = Math.max(max, Number(m[1]));
    }
    return max || null;
  },

  async searchPage(params, page) {
    const query = {};
    for (const [k, v] of Object.entries(params)) if (v) query[k] = v;
    if (page > 1) query.page = String(page);
    const tags = query.tags;
    delete query.tags;
    let path = '/search';
    if (tags && tags.length) path += '?' + tags.map((t) => 'tags%5B%5D=' + encodeURIComponent(t)).join('&');
    const doc = await this.getDoc(path, query);
    const items = this.parseCards(doc);
    const maxPage = this.maxPage(doc);
    const totalPages = items.length ? Math.max(maxPage || 1, page) : maxPage;
    return { items, page, totalPages, hasNext: !!totalPages && page < totalPages };
  },

  async feed(key, req) {
    if (key === 'category') return this.search({keyword: '', page: req.page, cursor: req.cursor, filters: req.options || {}});
    const page = Math.max(1, req.page || 1);
    const genre = this.genre();
    if (key === 'ranking') return this.searchPage({ genre, sort: (req.options && req.options.period) || '本週排行' }, page);
    if (key === 'uploads') return this.searchPage({ genre, sort: '最新上傳' }, page);
    return this.searchPage({ genre, sort: '最新上市' }, page);
  },

  async search(req) {
    const f = req.filters || {};
    const list = (v) => (Array.isArray(v) ? v : v ? [v] : []).map(String).filter(Boolean);
    const tags = [...new Set(list(f.tags).concat(...tagGroups.map(([key]) => list(f[key]))))];
    // Like the site form, a month narrows a chosen year ("2024 年 3 月") and is ignored otherwise.
    const date = /^\d{4} 年$/.test(f.date || '') && f.month ? `${f.date} ${f.month}` : f.date || '';
    return this.searchPage(
      {
        query: String(req.keyword || '').trim(), genre: this.genre(f.genre), sort: f.sort || '', tags,
        broad: f.broad === true && tags.length ? 'on' : '', date, duration: f.duration || '',
      },
      Math.max(1, req.page || 1)
    );
  },

  mediaUrl(value) {
    try {
      // 视频 CDN 会更换主机，按会话授权，只校验公网 HTTPS 与 MP4 路径。
      const url = new URL(String(value).trim(), this.BASE);
      return Park.url.parse(url.href, this.BASE, [url.hostname]) && /\.mp4$/i.test(url.pathname) ? url.href : null;
    } catch (_) { return null; }
  },

  parseSources(doc, download = false) {
    const found = new Map();
    const add = (value, label = '') => {
      const url = this.mediaUrl(value);
      if (!url) return;
      const named = /(?:^|\D)(\d{3,4})\s*p?(?:$|\s)/i.exec(label);
      const path = /[-_](\d{3,4})p\.mp4$/i.exec(new URL(url).pathname);
      const q = /\b4k\b/i.test(label) ? 2160 : Number(named?.[1] || path?.[1]);
      const quality = q >= 144 && q <= 4320 ? q : 0;
      if (!found.has(quality)) found.set(quality, url);
    };
    const player = doc.querySelector('#player-div-wrapper');
    const root = player || doc;
    for (const node of root.querySelectorAll('video source[src], video[src]')) {
      add(node.getAttribute('src'), node.getAttribute('size') || node.getAttribute('label'));
    }
    if (player || download || !found.size) {
      for (const link of (download ? doc : root).querySelectorAll('[data-url*=".mp4"], a[href*=".mp4"]')) {
        const url = link.getAttribute('data-url') || link.getAttribute('href');
        if (!player && !/[-_]\d{3,4}p\.mp4(?:[?#]|$)/i.test(url) && !(download && link.hasAttribute('data-quality'))) continue;
        add(url, link.getAttribute('size') || link.getAttribute('data-quality') || Park.html.text(link));
      }
    }
    if (player && !found.size) {
      for (const script of player.querySelectorAll('script')) {
        const match = /\b(?:const|let|var)\s+source\s*=\s*['"](https:\/\/[^'"\s]+\.mp4(?:\?[^'"\s]*)?)['"]/i.exec(script.textContent || '');
        if (match) add(match[1]);
      }
    }
    return [...found.entries()].sort((a, b) => b[0] - a[0]).map(([quality, url]) => ({ quality, url }));
  },

  async comments(value, req = {}) {
    const work = String(value), parent = req.parentId == null ? null : String(req.parentId), page = Math.max(1, Math.floor(Number(req.page) || 1));
    if (!/^\d{1,8}$/.test(work) || (parent && !/^\d+$/.test(parent))) throw Park.error('CONFIG', '评论参数无效');
    if (req.sort && req.sort !== 'default') throw Park.error('UNSUPPORTED', '评论暂不支持此操作');
    if (page > 1) return {items: [], page, hasNext: false};
    let path = '/loadReplies', params = {id: parent};
    if (!parent) {
      const detail = await this.getDoc('/watch', {v: work}), tab = detail.querySelector('#comment-tablink');
      const foreign = tab?.getAttribute('data-foreignid'), type = tab?.getAttribute('data-type');
      if (!/^\d+$/.test(foreign || '') || !/^[a-zA-Z]+$/.test(type || '')) throw Park.error('PARSE', '评论数据无效');
      path = '/loadComment'; params = {id: foreign, type, content: 'comment-tablink'};
    }
    // 同源公开评论沿用清单声明的浏览器读取，自定义请求头会使 Windows 切回原生传输。
    const response = this.http.ensureOk(await this.http.get(this.BASE + path, {params}));
    let data; try { data = response.json(); } catch (_) { throw Park.error('PARSE', '评论数据无效'); }
    const html = parent ? data.replies : data.comments;
    if (typeof html !== 'string') throw Park.error('PARSE', '评论数据无效');
    const doc = Park.html.parse(html), items = [], seen = new Set();
    for (const row of doc.querySelectorAll('.report-btn-wrapper')) {
      const actions = row.nextElementSibling;
      const id = parent ? row.querySelector('[data-reportable-id]')?.getAttribute('data-reportable-id') : actions?.querySelector('.load-replies-btn')?.getAttribute('data-commentid');
      const lines = row.querySelectorAll('.comment-index-text'), body = Park.comments.html(lines[1]?.innerHTML || '', this.BASE);
      if (!/^\d+$/.test(id || '') || !body.length || seen.has(id)) continue;
      const author = lines[0]?.querySelector('a')?.cloneNode(true), date = Park.html.text(author?.querySelector('span'));
      for (const span of author?.querySelectorAll('span') || []) span.remove();
      const avatar = row.querySelector('img') || row.previousElementSibling?.querySelector('img');
      const replyText = Park.html.text(actions?.querySelector('.load-replies-btn')), replyCount = Number(/(\d+)/.exec(replyText)?.[1]) || 0;
      seen.add(id); items.push({id, parentId: parent || undefined, author: {name: Park.html.text(author), avatar: Park.comments.url(avatar?.getAttribute('src'), this.BASE)},
        body, date, likes: Number(Park.html.text(actions?.querySelector('div > span:last-child'))) || 0, replyCount, repliesAvailable: !parent});
    }
    if (!items.length) throw Park.error('PARSE', '评论数据无效');
    return {items, page, hasNext: false};
  },
  async detail(id) {
    const doc = await this.getDoc('/watch', { v: id });
    const og = (p) => {
      const el = doc.querySelector(`meta[property="og:${p}"]`);
      return el ? el.getAttribute('content') || '' : '';
    };
    const title = Park.html.text(doc.querySelector('#shareBtn-title')) || og('title').replace(/\s*-\s*Hanime1\.me\s*$/i, '');
    if (!title) throw Park.error('NOT_FOUND', 'Hanime1 影片 {value0} 不存在或需要登录', { params: {value0: id} });
    const panel = Park.html.text(doc.querySelector('.video-description-panel'));
    const vd = /(?:觀看次數|观看次数)：\s*([\d.,]+\s*[萬万億亿]?)次\s*(\d{4}-\d{2}-\d{2})?/.exec(panel);
    const tags = [];
    for (const el of doc.querySelectorAll('.single-video-tag a')) {
      const href = el.getAttribute('href') || '';
      const m = /tags%5B%5D=([^&]+)|tags\[\]=([^&]+)/.exec(href);
      const name = (el.childNodes[0] && el.childNodes[0].textContent ? el.childNodes[0].textContent : el.textContent)
        .replace(/ /g, ' ')
        .trim();
      // Only real tag links carry tags[]; the add / remove buttons in the same box do not.
      if (!m || !name) continue;
      const tag = decodeURIComponent(m[1] || m[2]);
      if (!tags.some((t) => t.name === name)) tags.push({ name, keyword: '', filters: { tags: [tag], genre: '全部' } });
    }
    const artist = Park.html.text(doc.querySelector('#video-artist-name'));
    const playlist = doc.querySelector('#playlist-scroll');
    const series = playlist ? this.parseCards(playlist, true) : [];
    const relatedRoot = doc.querySelector('#related-tabcontent') || doc;
    const related = this.parseCards(relatedRoot).filter((it) => it.id !== String(id) && !series.some((s) => s.id === it.id));
    const video = doc.querySelector('video');
    const sources = this.parseSources(doc);
    return {
      id: String(id),
      title,
      subtitle: Park.html.text(doc.querySelector('.video-description-panel div:not(.hidden-xs)')) || '',
      cover: (video && video.getAttribute('poster')) || og('image'),
      coverAspect: 16 / 9,
      url: `${this.BASE}/watch?v=${id}`,
      authors: artist ? [artist] : [],
      views: vd ? Park.utils.parseCount(vd[1]) : null,
      uploaded: vd && vd[2] ? vd[2] : '',
      description: Park.html.text(doc.querySelector('.video-caption-text')) || og('description'),
      tags: tags.length ? [{ namespace: 'tag', label: '标签', tags }] : [],
      authorSearch: artist ? { keyword: artist, filters: { genre: '全部' } } : null,
      series,
      related: related.slice(0, 24),
      qualities: sources.map((s) => s.quality),
    };
  },

  /** Fresh, playable sources (URLs expire), best first, with the extra qualities from /download. */
  async videos(id) {
    const [watch, download] = await Promise.all([
      this.getDoc('/watch', { v: id }),
      this.getDoc('/download', { v: id }).catch(() => null),
    ]);
    const merged = new Map();
    for (const s of this.parseSources(watch).concat(download ? this.parseSources(download, true) : [])) {
      if (!merged.has(s.quality)) merged.set(s.quality, s.url);
    }
    if (merged.size > 1) merged.delete(0);
    const list = [...merged.entries()]
      .sort((a, b) => b[0] - a[0])
      .map(([quality, url]) => ({ quality, label: quality ? `${quality}P` : '原画', url, headers: { Referer: `${this.BASE}/` } }));
    if (!list.length) throw Park.error('NOT_FOUND', '没有找到可用的视频源（可能需要登录）');
    const preferred = Number(this.config.quality) || 1080;
    const best = list.find((s) => s.quality <= preferred) || list[list.length - 1];
    best.preferred = true;
    return list;
  },
});

})();

// 更新订阅维度由本站插件声明，保留原有浏览入口。
Park.enableUpdateSubscriptions(Park.__pending, {"dimensions":[{"key":"search","label":"搜索关键词","hint":"输入作品、作者或话题关键词"},{"key":"filter","label":"标签或作者筛选","hint":"从详情页标签菜单添加"}],"searchFilters":{"sort":"最新上市"}});
