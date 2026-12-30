import { useEffect, useState, type ReactNode } from "react";
import { accountAction, currentAccount, restoreSession, switchAccount } from "./session";
import "./accounts.css";

const actions = {
  login: "Войти", register: "Получить код", forgot: "Получить код",
  verify: "Подтвердить почту", reset: "Сохранить пароль",
  "change-password": "Сохранить пароль",
};
type Page = keyof typeof actions;

function AccountForm({ settings = false }: { settings?: boolean }) {
  const [step, setStep] = useState<Page>(settings ? "change-password" : "login");
  const [email, setEmail] = useState("");
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const proof = step === "verify" || step === "reset";
  const changing = step === "change-password";
  function show(next: Page, text = "") {
    setStep(next);
    setNotice(text);
  }
  async function send(action: string, fields?: FormData) {
    if (busy) return;
    setBusy(true);
    setNotice("");
    try {
      await accountAction(action, {
        ...(!settings && { email: email.trim() }),
        ...(fields && Object.fromEntries(fields) as Record<string, string>),
      });
      if (["register", "resend", "forgot"].includes(action)) {
        show(action === "forgot" ? "reset" : "verify",
          "Если адрес подходит, письмо с кодом придёт в ближайшие минуты. Код действует 15 минут.");
      } else if (action === "verify" || action === "reset") {
        show("login", "Пароль сохранён. Войдите в дневник.");
      } else {
        switchAccount();
      }
    } catch (error) {
      setNotice(error instanceof TypeError ? "Для этого нужна связь с сервером." :
        error instanceof Error ? error.message : "Повторите попытку.");
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      {!settings && <h1>{step === "login" ? "Вход в дневник" :
        step === "forgot" || step === "reset" ? "Новый пароль" : "Регистрация"}</h1>}
      <form key={step} onSubmit={(event) => {
        event.preventDefault();
        void send(step, new FormData(event.currentTarget));
      }}>
        <fieldset disabled={busy}>
          {!settings && <label className="form-field"><span>Электронная почта</span>
            <input autoComplete="email" type="email" value={email} required
              onChange={(e) => setEmail(e.target.value)} readOnly={proof} /></label>}
          {proof && <label className="form-field"><span>Код из письма</span>
            <input name="code" autoComplete="one-time-code" required maxLength={128} /></label>}
          {(changing || step === "login") && <label className="form-field">
            <span>{changing ? "Текущий пароль" : "Пароль"}</span>
            <input name={changing ? "current" : "password"} autoComplete="current-password"
              type="password" required maxLength={128} /></label>}
          {(proof || changing) && <label className="form-field"><span>Новый пароль</span>
            <input name="password" type="password" autoComplete="new-password"
              minLength={15} maxLength={128} required placeholder="От 15 символов" /></label>}
          <button className="primary-button" type="submit">{actions[step]}</button>
          {proof && <button type="button" className="secondary-button"
            onClick={() => send(step === "reset" ? "forgot" : "resend")}>Отправить код ещё раз</button>}
        </fieldset>
      </form>
      {notice && <p role="status">{notice}</p>}
      {!settings && (step === "login" ? <>
        <button disabled={busy} className="secondary-button" onClick={() => show("register")}>Создать аккаунт</button>
        <button disabled={busy} className="account-link" onClick={() => show("forgot")}>Забыли пароль?</button>
      </> : <button disabled={busy} className="account-link" onClick={() => show("login")}>Ко входу</button>)}
      {settings && <>
        <button disabled={busy} className="secondary-button" onClick={() => send("logout")}>Выйти</button>
        <button disabled={busy} className="account-link" onClick={() => send("revoke-all")}>Выйти на всех устройствах</button>
      </>}
    </>
  );
}

export function AccountSettings() {
  const account = currentAccount();
  if (!account?.id) return null;
  return <section className="settings-card account">
    <h3>Аккаунт</h3>
    <p>{account.email}</p>
    <details>
      <summary>Сменить пароль или выйти</summary>
      <p>При смене пароля все устройства выйдут из аккаунта. Черновики останутся на устройстве.</p>
    </details>
    <AccountForm settings />
  </section>;
}

let initial: ReturnType<typeof restoreSession> | undefined;
export function AccountGate({ children }: { children: ReactNode }) {
  const [screen, setScreen] = useState<"loading" | "login" | "error" | "diary">("loading");
  useEffect(() => {
    let active = true;
    let timer: number;
    function lock() {
      document.body.hidden = true;
      location.reload();
    }
    function storage(event: StorageEvent) {
      if (event.key === "neroops-login" || event.key === null) lock();
    }
    function back(event: PageTransitionEvent) {
      if (event.persisted) lock();
    }
    function expire() {
      const expires = currentAccount()?.expires;
      if (!expires) return;
      const remaining = expires * 1000 - Date.now();
      if (remaining <= 0) lock();
      else timer = window.setTimeout(expire, Math.min(remaining, 86400000));
    }
    window.addEventListener("storage", storage);
    window.addEventListener("pageshow", back);
    initial ??= restoreSession();
    initial.then((state) => {
      if (!active) return;
      setScreen(state.enabled && !state.id ? "login" : "diary");
      expire();
    }).catch(() => active && setScreen("error"));
    return () => {
      active = false;
      window.clearTimeout(timer);
      window.removeEventListener("storage", storage);
      window.removeEventListener("pageshow", back);
    };
  }, []);
  if (screen === "diary") return children;
  return <main className="account-page">
    <section className="settings-card account">
      <p className="eyebrow">NeroOps</p>
      {screen === "login" ? <AccountForm /> : screen === "error" ?
        <><p>Не удалось проверить доступ. Подключитесь к интернету.</p>
          <button className="primary-button" onClick={() => location.reload()}>Повторить</button></> :
        <p>Проверяем доступ…</p>}
    </section>
  </main>;
}
