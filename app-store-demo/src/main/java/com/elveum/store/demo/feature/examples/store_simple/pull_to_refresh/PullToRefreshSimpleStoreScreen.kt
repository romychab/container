package com.elveum.store.demo.feature.examples.store_simple.pull_to_refresh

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
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil.compose.AsyncImage
import com.elveum.store.demo.ui.components.DemoScaffold
import com.elveum.store.demo.ui.theme.Dimens
import com.elveum.store.load.StoreResult
import com.elveum.store.load.invalidate
import com.elveum.store.load.isBackgroundLoading

@Composable
fun PullToRefreshSimpleStoreScreen() = DemoScaffold(
    title = "Pull to Refresh",
    scrollable = false,
    description = """
        **SimpleStore** supports silent reloading: observing it with a custom request
        with enabled **keepContentOnLoadAndError** option keeps the current result on screen
        while **invalidate** reloads the data, even if the reload fails.

        A failed refresh is reported via **backgroundLoadState**, and is displayed in a toast.
        Turn on **Enable Errors** and pull the list to see it.
    """.trimIndent()
) {
    val viewModel: PullToRefreshSimpleStoreViewModel = hiltViewModel()
    val state by viewModel.stateFlow.collectAsState()

    Row(
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = state.isErrorsEnabled,
            onCheckedChange = { viewModel.toggleErrors() },
        )
        Text("Enable Errors")
    }

    PullToRefreshBox(
        isRefreshing = state.catsResult.isBackgroundLoading(),
        onRefresh = state.catsResult::invalidate,
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
    ) {
        when (val finalResult = state.catsResult) {
            StoreResult.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            is StoreResult.Loaded -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(finalResult.value) { cat ->
                        CatCard(cat)
                    }
                }
            }
            is StoreResult.Failed -> {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Failed to load cats")
                    Button(onClick = finalResult::invalidate) {
                        Text("Try Again")
                    }
                }
            }
        }
    }
}

@Composable
private fun CatCard(cat: CatsRepository.Cat) {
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
