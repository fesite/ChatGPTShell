package com.fesit.chatgptshell;

import android.app.Activity;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.Toast;

public class SettingsActivity extends Activity {
    private Switch proxySwitch;
    private View proxyFields;
    private EditText hostInput;
    private EditText portInput;
    private EditText usernameInput;
    private EditText passwordInput;
    private RadioGroup schemeGroup;
    private Button saveButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        EdgeToEdge.apply(this, findViewById(R.id.root), true);

        proxySwitch = findViewById(R.id.switchProxy);
        proxyFields = findViewById(R.id.proxyFields);
        hostInput = findViewById(R.id.editHost);
        portInput = findViewById(R.id.editPort);
        usernameInput = findViewById(R.id.editUsername);
        passwordInput = findViewById(R.id.editPassword);
        schemeGroup = findViewById(R.id.radioScheme);
        saveButton = findViewById(R.id.btnSave);

        ImageButton backButton = findViewById(R.id.btnSettingsBack);
        backButton.setOnClickListener(v -> finish());
        saveButton.setOnClickListener(v -> saveAndFinish());

        ProxySettings current = ProxySettings.load(this);
        proxySwitch.setChecked(current.enabled);
        hostInput.setText(current.host);
        hostInput.setSelection(hostInput.getText().length());
        portInput.setText(String.valueOf(current.port));
        portInput.setSelection(portInput.getText().length());
        usernameInput.setText(current.username);
        passwordInput.setText(current.password);
        if (ProxySettings.SCHEME_HTTPS.equals(current.scheme)) {
            schemeGroup.check(R.id.radioHttps);
        } else if (ProxySettings.SCHEME_SOCKS.equals(current.scheme)) {
            schemeGroup.check(R.id.radioSocks);
        } else {
            schemeGroup.check(R.id.radioHttp);
        }
        setFieldsEnabled(current.enabled);

        proxySwitch.setOnCheckedChangeListener((buttonView, isChecked) -> setFieldsEnabled(isChecked));
        passwordInput.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || enter) {
                saveAndFinish();
                return true;
            }
            return false;
        });
    }

    private void setFieldsEnabled(boolean enabled) {
        proxyFields.setAlpha(enabled ? 1f : 0.45f);
        setInputsEnabled(proxyFields, enabled);
    }

    private void setInputsEnabled(View view, boolean enabled) {
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                setInputsEnabled(group.getChildAt(i), enabled);
            }
        } else if (view instanceof EditText || view instanceof RadioButton) {
            view.setEnabled(enabled);
        }
    }

    private void saveAndFinish() {
        hostInput.setError(null);
        portInput.setError(null);
        usernameInput.setError(null);

        ProxySettings previous = ProxySettings.load(this);
        ProxySettings updated;
        if (!proxySwitch.isChecked()) {
            updated = new ProxySettings(false, previous.scheme, previous.host, previous.port,
                    previous.username, previous.password);
            updated.save(this);
            Toast.makeText(this, R.string.proxy_off_saved, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        String rawHost = hostInput.getText().toString().trim();
        int hostError = validateHost(rawHost);
        if (hostError != 0) {
            hostInput.setError(getString(hostError));
            hostInput.requestFocus();
            return;
        }

        String rawPort = portInput.getText().toString().trim();
        if (rawPort.isEmpty()) {
            portInput.setError(getString(R.string.port_required));
            portInput.requestFocus();
            return;
        }
        int port;
        try {
            port = Integer.parseInt(rawPort);
        } catch (NumberFormatException e) {
            port = -1;
        }
        if (port < 1 || port > 65535) {
            portInput.setError(getString(R.string.port_invalid));
            portInput.requestFocus();
            return;
        }

        String scheme;
        int checked = schemeGroup.getCheckedRadioButtonId();
        if (checked == R.id.radioHttps) {
            scheme = ProxySettings.SCHEME_HTTPS;
        } else if (checked == R.id.radioSocks) {
            scheme = ProxySettings.SCHEME_SOCKS;
        } else {
            scheme = ProxySettings.SCHEME_HTTP;
        }

        String username = usernameInput.getText().toString().trim();
        String password = passwordInput.getText().toString();
        if (username.isEmpty() && !password.isEmpty()) {
            usernameInput.setError(getString(R.string.username_required));
            usernameInput.requestFocus();
            return;
        }

        updated = new ProxySettings(true, scheme, ProxySettings.normalizeHost(rawHost), port,
                username, password);
        updated.save(this);
        Toast.makeText(this, R.string.proxy_saved, Toast.LENGTH_SHORT).show();
        finish();
    }

    private int validateHost(String rawHost) {
        if (rawHost.isEmpty()) {
            return R.string.host_required;
        }
        if (rawHost.contains("://")) {
            return R.string.host_no_scheme;
        }
        if (looksLikeHostAndPort(rawHost)) {
            return R.string.host_no_port;
        }
        if (ProxySettings.normalizeHost(rawHost) == null) {
            return R.string.host_invalid;
        }
        return 0;
    }

    private boolean looksLikeHostAndPort(String rawHost) {
        if (rawHost.matches("^\\[[^\\]]+\\]:\\d+$")) {
            return true;
        }
        int firstColon = rawHost.indexOf(':');
        if (firstColon <= 0 || firstColon != rawHost.lastIndexOf(':')) {
            return false;
        }
        String suffix = rawHost.substring(firstColon + 1);
        if (suffix.isEmpty()) {
            return false;
        }
        for (int i = 0; i < suffix.length(); i++) {
            if (!Character.isDigit(suffix.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
