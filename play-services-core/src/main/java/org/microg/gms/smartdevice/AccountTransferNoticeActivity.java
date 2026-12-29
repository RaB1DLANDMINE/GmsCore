package org.microg.gms.smartdevice;

import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.gms.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class AccountTransferNoticeActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.wear_account_transfer_title)
                .setMessage(R.string.wear_account_transfer_unavailable)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> finish())
                .setOnDismissListener(dialog -> finish())
                .show();
    }
}
