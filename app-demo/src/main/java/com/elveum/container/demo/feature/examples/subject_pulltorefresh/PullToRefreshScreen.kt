package com.elveum.container.demo.feature.examples.subject_pulltorefresh

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil.compose.AsyncImage
import com.elveum.container.BackgroundLoadState
import com.elveum.container.LoadConfig
import com.elveum.container.demo.feature.examples.subject_pulltorefresh.CatsRepository.Cat
import com.elveum.container.demo.ui.components.DemoScaffold
import com.elveum.container.demo.ui.theme.Dimens
import com.elveum.container.handleErrorOnce

@Composable
fun PullToRefreshScreen() = DemoScaffold(
    title = "Pull to Refresh",
    scrollable = false,
    description = """
        LazyFlowSubject supports silent reloading: calling reload with
        **LoadConfig.SilentLoadingAndError** restarts the loader and keeps the current result
        on screen, even if the reload fails.

        The **backgroundLoadState** metadata indicates whether a background load is in progress,
        which drives the pull-to-refresh indicator without hiding the existing content.
        A failed refresh is reported there as well, and is displayed in a snackbar.
    """.trimIndent()
) {
    val viewModel: PullToRefreshViewModel = hiltViewModel()
    val container by viewModel.stateFlow.collectAsState()
    val failEnabled by viewModel.isErrorFlagEnabledFlow.collectAsState()
    val backgroundLoadState = container.backgroundLoadState
    val snackbarHostState = remember { SnackbarHostState() }

    // Every reload goes through the Loading state, so each failure shows a new snackbar,
    // and starting a new refresh hides the previous one.
    LaunchedEffect(backgroundLoadState) {
        backgroundLoadState.handleErrorOnce { exception ->
            snackbarHostState.showSnackbar(
                message = exception.message ?: "Failed to refresh",
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = failEnabled,
            onCheckedChange = { viewModel.toggleErrorFlag() },
        )
        Text("Simulate failures")
    }

    PullToRefreshBox(
        isRefreshing = backgroundLoadState == BackgroundLoadState.Loading,
        onRefresh = { container.reload(LoadConfig.SilentLoadingAndError) },
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
    ) {
        container.fold(
            onPending = { CircularProgressIndicator(Modifier.align(Alignment.Center)) },
            onSuccess = { state ->
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(state.cats) { cat ->
                        CatCard(cat)
                    }
                }
            },
            // only if there is no content to keep, e.g. the first load has failed
            onError = { exception ->
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("${exception.message}")
                    Button(onClick = ::reload) {
                        Text("Try Again")
                    }
                }
            },
        )
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun CatCard(cat: Cat) {
    ElevatedCard(
        modifier = Modifier.padding(vertical = Dimens.SmallPadding)
    ) {
        Row(
            modifier = Modifier.padding(all = Dimens.SmallPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.SmallSpace),
        ) {
            AsyncImage(
                model = cat.imageUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape),
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = cat.name,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = cat.description,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
